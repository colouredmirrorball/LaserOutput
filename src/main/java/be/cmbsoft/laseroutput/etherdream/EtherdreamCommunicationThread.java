package be.cmbsoft.laseroutput.etherdream;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import be.cmbsoft.ilda.IldaPoint;
import processing.core.PVector;

import static be.cmbsoft.laseroutput.etherdream.Etherdream.log;
import static be.cmbsoft.laseroutput.etherdream.Etherdream.logException;
import static be.cmbsoft.laseroutput.etherdream.EtherdreamPlaybackState.PLAYING;
import static be.cmbsoft.laseroutput.etherdream.EtherdreamPlaybackState.PREPARED;

/**
 * Streams points to an Ether Dream.
 * <p>
 * Frames are not sent as a whole. Instead, the DAC buffer is kept filled to a target level that corresponds to the
 * latency, which adapts to how long the stream stalls (see registerStall). After every reply, the current fullness
 * is estimated (reported fullness minus what was played since
 * the reply arrived), and the shortfall is topped up with points read from the current frame, continuing where the
 * previous command stopped. A new frame starts only once the current one has been sent completely; when no new frame
 * arrived in the meantime, the current one is repeated.
 * <p>
 * One command is in flight at a time: each reply carries a fresh buffer status, which keeps the estimate accurate,
 * and the firmware may drop replies when many commands are pipelined.
 */
public class EtherdreamCommunicationThread extends Thread
{
    /**
     * Run with -Detherdream.verbose=true to log every command sent and every state change. That is several hundred
     * lines per second while playing, so only use it to chase a problem.
     */
    private static final boolean VERBOSE                    = Boolean.getBoolean("etherdream.verbose");
    /*
     * The latency adapts to the longest stall the buffer had to cover recently. A stall is how much of the buffer
     * drained before a refill arrived: the round trip, the wait for room, timer overshoot, garbage collection pauses.
     * The latency rises at once when a stall is longer than the ones remembered, and drops slowly as they are
     * forgotten, so rare spikes stay covered for a while.
     */
    private static final double  MIN_LATENCY_MS             = 10;
    private static final double  MAX_LATENCY_MS             = 200;
    private static final double  LATENCY_SAFETY_FACTOR      = 1.5;
    private static final double  LATENCY_FLOOR_MS           = 5;
    /**
     * Stall assumed at the start: gives a latency of 50 ms until the stream has shown what it needs.
     */
    private static final double  INITIAL_STALL_MS           = 30;
    private static final double  STALL_HALF_LIFE_NANOS      = 30_000_000_000.0;
    /**
     * Don't bother sending fewer points than this: wait until this much room is available.
     */
    private static final int     MIN_CHUNK                  = 50;
    private static final int     MAX_CHUNK                  = 1000;
    /**
     * The target fullness never comes closer than this to the buffer capacity.
     */
    private static final int     CAPACITY_MARGIN            = 100;
    /**
     * Blanked points streamed when there is no frame to show, at the last position, to keep the stream alive.
     */
    private static final int     BLANK_FRAME_POINTS         = 100;
    /**
     * Without a new frame for this long, playback is stopped.
     */
    private static final long    NO_FRAME_TIMEOUT_NANOS     = 1_000_000_000L;
    private static final long    NAK_SUMMARY_INTERVAL_NANOS = 1_000_000_000L;
    private static final long    WARNING_INTERVAL_NANOS     = 5_000_000_000L;

    private final    InetAddress        address;
    private final    Etherdream         etherdream;
    private final    int                maxBufferSize;
    private volatile boolean            halted;
    private          Socket             socket;
    private          OutputStream       output;
    private          InputStream        input;
    // Written by other threads, read by this thread
    private volatile int                targetPps;
    private volatile List<IldaPoint>    nextFrame;
    private volatile long               lastFrameTime;
    // Only touched by this thread (lastResponse is also read from outside through getLastResponse())
    private          State              state               = State.INIT;
    private volatile EtherdreamResponse lastResponse;
    private          long               lastResponseTime;
    private          List<IldaPoint>    playingFrame;
    private          int                cursor;
    private          IldaPoint          lastSentPoint;
    private          int                playbackRate;
    private          boolean            rateChangePending;
    private          String             lastSentDescription = "nothing";
    private          int                consecutiveNaks;
    private          long               nakRunStartTime;
    private          long               lastNakSummaryTime;
    private          long               lastUnderflowWarningTime;
    // Adaptive latency
    private          double             peakStallMillis     = INITIAL_STALL_MS;
    private          long               peakStallTime       = System.nanoTime();
    private volatile double             latencyMillis       = latencyFor(INITIAL_STALL_MS);
    private          double             lastLoggedLatency   = latencyMillis;
    // The number of points in the 'd' command waiting for its reply, 0 when another command is
    private          int                inFlightPoints;
    // Only touched by the render thread
    private          int                lastLoggedFrameSize = 0;

    EtherdreamCommunicationThread(InetAddress address, Etherdream etherdream)
    {
        setName("EtherdreamCommunicationThread");
        this.address = address;
        this.etherdream = etherdream;
        this.maxBufferSize = etherdream.getBroadcast().getBufferCapacity();
    }

    private static double latencyFor(double stallMillis)
    {
        return Math.max(MIN_LATENCY_MS,
            Math.min(MAX_LATENCY_MS, stallMillis * LATENCY_SAFETY_FACTOR + LATENCY_FLOOR_MS));
    }

    public boolean isHalted()
    {
        return halted;
    }

    private static long millisSince(long start, long now)
    {
        return (now - start) / 1_000_000;
    }

    @Override
    public void run()
    {
        // DO NOT FIX THE TYPO BELOW!!! Everything breaks when you do.
        log("starting etherdream communicaiton thread");

        while (!halted)
        {
            try
            {
                if (socket == null || socket.isClosed())
                {
                    connect();
                }
                socket.setSoTimeout(500);

                ByteBuffer buffer = ByteBuffer.allocate(22);
                buffer.order(ByteOrder.LITTLE_ENDIAN);

                boolean endOfStream   = false;
                int     receivedChars = 0;
                try
                {
                    while (!endOfStream)
                    {
                        // Blocks until we received an input from the Etherdream
                        int b = input.read();
                        if (b < 0 || ++receivedChars >= buffer.capacity())
                        {
                            endOfStream = true;
                        }
                        else
                        {
                            buffer.put((byte) (b & 0xff));
                        }
                    }
                }
                catch (SocketTimeoutException e)
                {
                    State oldState = state;
                    state = state.stateWhenTimeout(this);
                    if (oldState != state)
                    {
                        log("State updated from " + oldState + " to " + state + " after a timeout");
                        sendCommand();
                    }
                }
                catch (SocketException exception)
                {
                    logException(exception);
                    etherdream.setConnectionFailed();
                    return;
                }
                if (endOfStream)
                {
                    processReply(buffer);
                }

            }
            catch (Exception exception)
            {
                logException(exception);
            }
        }
        if (socket != null)
        {
            try
            {
                log("Sending stop command...");
                state = State.STOP;
                sendCommand();
                socket.close();
            }
            catch (IOException e)
            {
                logException(e);
            }
        }
        etherdream.setConnectionFailed();
    }

    private void processReply(ByteBuffer buffer) throws IOException
    {
        try
        {
            EtherdreamResponse previous = lastResponse;
            EtherdreamResponse response = processResponse(buffer.array());
            long               now      = System.nanoTime();
            lastResponse = response;
            lastResponseTime = now;

            EtherdreamResponseStatus status   = EtherdreamResponseStatus.get(response.getResponse().state);
            boolean                  ack      = status == EtherdreamResponseStatus.ACK;
            State                    oldState = state;
            state = ack ? state.stateWhenAck(this) : state.stateWhenNak(this);
            if (ack)
            {
                logNakRecovery(now);
            }
            else
            {
                logNak(response, oldState, now);
            }
            if (!handlePlaybackProblems(previous, response, oldState, now) && ack)
            {
                measureStall(previous, response, now);
            }
            inFlightPoints = 0;
            if (VERBOSE && oldState != state)
            {
                log("State " + oldState + " -> " + state + " (" + status + ", fullness "
                    + response.getStatus().getBufferFullness() + "/" + maxBufferSize + ")");
            }
            if (halted)
            {
                //Somebody could have requested a stop during previous steps
                state = State.STOP;
            }
            if (state == State.CHECK_STATUS && PLAYING == response.getStatus().getPlaybackState())
            {
                // Don't flood the DAC with pings
                sleep(25);
            }
            sendCommand();
        }
        catch (IllegalStateException e)
        {
            logException(e);
        }
        catch (InterruptedException e)
        {
            interrupt();
            halted = true;
        }
    }

    /**
     * Logs the first NAK of a run in full, then one summary per second while the run lasts, instead of every NAK.
     */
    private void logNak(EtherdreamResponse response, State stateWhenSent, long now)
    {
        consecutiveNaks++;
        if (consecutiveNaks == 1)
        {
            nakRunStartTime = now;
            lastNakSummaryTime = now;
            log("We got a NAK! From " + etherdream.getBroadcast().getMac() + " in state " + stateWhenSent
                + ", next state: " + state);
            log("  Sent: " + lastSentDescription);
            log("  " + response);
        }
        else if (now - lastNakSummaryTime >= NAK_SUMMARY_INTERVAL_NANOS)
        {
            lastNakSummaryTime = now;
            log("Still getting NAKs: " + consecutiveNaks + " in a row over " + millisSince(nakRunStartTime, now)
                + " ms. Last sent: " + lastSentDescription + ". " + response);
        }
    }

    private void logNakRecovery(long now)
    {
        if (consecutiveNaks > 0)
        {
            log("Recovered after " + consecutiveNaks + " NAK(s) over " + millisSince(nakRunStartTime, now)
                + " ms, state now " + state);
            consecutiveNaks = 0;
        }
    }

    /**
     * An empty buffer while playing, or playback ending without us asking for it, means the stream could not keep
     * up: the buffer had to cover a stall longer than the latency. The latency is raised to cover such a stall.
     *
     * @return whether there was a problem
     */
    private boolean handlePlaybackProblems(EtherdreamResponse previous, EtherdreamResponse response,
        State stateWhenSent, long now)
    {
        if (stateWhenSent == State.STOP)
        {
            return false;
        }
        EtherdreamStatus status     = response.getStatus();
        boolean          wasPlaying = previous != null && PLAYING == previous.getStatus().getPlaybackState();
        String           problem    = null;
        if (wasPlaying && PLAYING != status.getPlaybackState())
        {
            problem = "Playback stopped by the DAC (state now " + status.getPlaybackState() + ")";
        }
        else if (PLAYING == status.getPlaybackState() && status.getBufferFullness() == 0)
        {
            problem = "DAC buffer ran empty";
        }
        if (problem == null)
        {
            return false;
        }
        double before = latencyMillis;
        // The stall was at least as long as the latency was
        registerStall(before, now, problem);
        if (now - lastUnderflowWarningTime >= WARNING_INTERVAL_NANOS)
        {
            lastUnderflowWarningTime = now;
            log(problem + " at a latency of " + Math.round(before) + " ms. Last sent: " + lastSentDescription);
        }
        return true;
    }

    /**
     * How much of the buffer drained between the previous reply and the arrival of the last data command, in
     * milliseconds. The reply reports the fullness with that command's points in it; without them, it shows how low
     * the buffer got.
     */
    private void measureStall(EtherdreamResponse previous, EtherdreamResponse response, long now)
    {
        EtherdreamStatus status = response.getStatus();
        if (inFlightPoints == 0 || previous == null || PLAYING != status.getPlaybackState()
            || PLAYING != previous.getStatus().getPlaybackState())
        {
            return;
        }
        int lowest  = status.getBufferFullness() - inFlightPoints;
        int drained = Math.max(0, previous.getStatus().getBufferFullness() - lowest);
        registerStall(drained * 1000.0 / drainRate(), now, null);
    }

    /**
     * Remembers a stall when it's longer than the (fading) longest one so far, and sets the latency to cover the
     * longest one.
     */
    private void registerStall(double stallMillis, long now, String reason)
    {
        double faded = peakStallMillis * Math.pow(0.5, (now - peakStallTime) / STALL_HALF_LIFE_NANOS);
        peakStallMillis = Math.max(stallMillis, faded);
        peakStallTime = now;
        latencyMillis = latencyFor(peakStallMillis);

        double change = latencyMillis - lastLoggedLatency;
        if (Math.abs(change) >= Math.max(5, lastLoggedLatency / 4))
        {
            log("Latency " + (change > 0 ? "raised" : "lowered") + " from " + Math.round(lastLoggedLatency) + " to "
                + Math.round(latencyMillis) + " ms" + (change > 0 ? ", after a stall of " + Math.round(stallMillis)
                + " ms" + (reason == null ? "" : " (" + reason + ")") : ""));
            lastLoggedLatency = latencyMillis;
        }
    }

    public void project(List<IldaPoint> points, int pps)
    {
        this.targetPps = pps;
        List<IldaPoint> frame = points == null || points.isEmpty() ? null : new CopyOnWriteArrayList<>(points);
        logFrameSizeChange(frame == null ? 0 : frame.size());
        if (frame != null)
        {
            lastFrameTime = System.nanoTime();
        }
        this.nextFrame = frame;
    }

    private void logFrameSizeChange(int size)
    {
        int previous = lastLoggedFrameSize;
        if (Math.abs(size - previous) <= Math.max(200, previous / 4))
        {
            return;
        }
        lastLoggedFrameSize = size;
        log("Frame size changed from " + previous + " to " + size + " points");
    }

    /**
     * How far ahead of the laser the stream runs, in milliseconds: how long the buffer is meant to last. Adjusts
     * itself to the stalls the stream has to cover, and is limited by the buffer capacity. -1 when not playing.
     */
    public int getLatency()
    {
        if (!isPlaying())
        {
            return -1;
        }
        return (int) Math.round(targetFullness() * 1000.0 / drainRate());
    }

    public void halt()
    {
        log("Requested to halt");
        halted = true;
    }

    public EtherdreamResponse getLastResponse()
    {
        return lastResponse;
    }

    private boolean noFrameForTooLong()
    {
        return !hasFrame() && System.nanoTime() - lastFrameTime > NO_FRAME_TIMEOUT_NANOS;
    }

    private boolean hasFrame()
    {
        return nextFrame != null;
    }

    private EtherdreamResponse processResponse(byte[] array)
    {
        return new EtherdreamResponse(array);
    }

    private void connect() throws IOException
    {
        log("Connecting to " + address + " (" + etherdream.getBroadcast().getMac() + "), buffer capacity "
            + maxBufferSize + " points");
        socket = new Socket(address, 7765);
        socket.setSoTimeout(5000);
        output = socket.getOutputStream();
        input = socket.getInputStream();
    }

    private void sendCommand() throws IOException
    {
        EtherdreamCommand messageToSend = state.generateMessage(this);
        if (messageToSend != null)
        {
            if (state != State.SEND_DATA)
            {
                // Commands sent while streaming are described where they are built, with their buffer numbers
                lastSentDescription = "'" + messageToSend.getCommandChar() + "' in state " + state;
            }
            if (VERBOSE)
            {
                log("-> " + lastSentDescription);
            }
            output.write(messageToSend.getBytes());
            output.flush();
        }
    }

    /**
     * The reported fullness minus what was played since the reply arrived. The DAC sent the reply somewhat earlier,
     * so the real fullness is a bit lower: the estimate errs on the safe side.
     */
    private int estimatedFullness(long now)
    {
        EtherdreamResponse response = lastResponse;
        if (response == null)
        {
            return 0;
        }
        int reported = response.getStatus().getBufferFullness();
        if (!isPlaying())
        {
            return reported;
        }
        long played = (now - lastResponseTime) * drainRate() / 1_000_000_000L;
        return (int) Math.max(0, reported - played);
    }

    private boolean isFilledForStart()
    {
        EtherdreamResponse response = lastResponse;
        return response != null && response.getStatus().getBufferFullness() >= targetFullness() - MIN_CHUNK;
    }

    private int targetFullness()
    {
        int points = (int) (drainRate() * latencyMillis / 1000);
        return Math.max(2 * MIN_CHUNK, Math.min(points, maxBufferSize - CAPACITY_MARGIN));
    }

    /**
     * Points per second the buffer drains at: the rate the DAC reports while playing, otherwise the requested one.
     */
    private int drainRate()
    {
        EtherdreamResponse response = lastResponse;
        int                reported = response == null ? 0 : response.getStatus().getPointRate();
        return isPlaying() && reported > 0 ? reported : Math.max(1, targetPps);
    }

    private boolean isPlaying()
    {
        EtherdreamResponse response = lastResponse;
        return response != null && PLAYING == response.getStatus().getPlaybackState();
    }

    /**
     * Whether the point rate should change. A rate change is queued with 'q' and takes effect when the DAC plays a
     * point that has the rate change bit set.
     */
    private boolean rateChangeNeeded()
    {
        int pps = targetPps;
        return isPlaying() && !rateChangePending && pps > 0 && pps != playbackRate
            && pps <= etherdream.getBroadcast().getMaxPointRate();
    }

    /**
     * The next command while streaming: a rate change when the point rate changed, otherwise enough points to bring
     * the buffer back to the target fullness. When the buffer is still close to the target, this first waits until
     * at least MIN_CHUNK points of room are available.
     */
    private EtherdreamCommand generateStreamCommand()
    {
        if (rateChangeNeeded())
        {
            lastSentDescription = "'q' to change the point rate from " + playbackRate + " to " + targetPps;
            playbackRate = targetPps;
            rateChangePending = true;
            return new EtherdreamPointRateCommand(playbackRate);
        }

        long now    = System.nanoTime();
        int  target = targetFullness();
        int  need   = target - estimatedFullness(now);
        long waited = 0;
        while (need < MIN_CHUNK)
        {
            if (!isPlaying() || halted)
            {
                // Nothing drains the buffer, so waiting won't help. The reply to the ping decides what's next.
                lastSentDescription = "'?' as the buffer is full enough, fullness "
                    + lastResponse.getStatus().getBufferFullness() + ", target " + target;
                return new EtherdreamPingCommand();
            }
            long waitNanos = 500_000L + (MIN_CHUNK - need) * 1_000_000_000L / drainRate();
            try
            {
                sleep(waitNanos / 1_000_000, (int) (waitNanos % 1_000_000));
            }
            catch (InterruptedException e)
            {
                interrupt();
                halted = true;
                lastSentDescription = "'?' after being interrupted";
                return new EtherdreamPingCommand();
            }
            long later = System.nanoTime();
            waited += later - now;
            now = later;
            target = targetFullness();
            need = target - estimatedFullness(now);
        }

        int             count      = Math.min(need, MAX_CHUNK);
        boolean         rateChange = rateChangePending;
        List<IldaPoint> points     = takePoints(count);
        rateChangePending = false;
        inFlightPoints = count;
        lastSentDescription = "'d' with " + count + " points" + (rateChange ? " (with rate change)" : "")
            + ", estimated fullness " + (target - need) + " (reported " + lastResponse.getStatus().getBufferFullness()
            + ", " + millisSince(lastResponseTime, now) + " ms ago" + (waited > 0 ? ", waited " + millisSince(0,
            waited) + " ms" : "") + "), target " + target + "/" + maxBufferSize;
        return new EtherdreamWriteDataCommand(points, rateChange);
    }

    /**
     * Reads the next points of the stream, moving on to the newest frame whenever the current one is done.
     */
    private List<IldaPoint> takePoints(int count)
    {
        List<IldaPoint> points = new ArrayList<>(count);
        while (points.size() < count)
        {
            if (playingFrame == null || cursor >= playingFrame.size())
            {
                List<IldaPoint> frame = nextFrame;
                playingFrame = frame != null ? frame : blankFrame();
                cursor = 0;
            }
            int end = Math.min(playingFrame.size(), cursor + count - points.size());
            points.addAll(playingFrame.subList(cursor, end));
            cursor = end;
        }
        lastSentPoint = points.get(points.size() - 1);
        return points;
    }

    private List<IldaPoint> blankFrame()
    {
        PVector         position = lastSentPoint == null ? new PVector() : lastSentPoint.getPosition();
        List<IldaPoint> blank    = new ArrayList<>(BLANK_FRAME_POINTS);
        for (int i = 0; i < BLANK_FRAME_POINTS; i++)
        {
            blank.add(new IldaPoint(position.x, position.y, position.z, 0, 0, 0, true));
        }
        return blank;
    }

    /**
     * After playback ended, the next start begins at the start of the newest frame with the requested rate.
     */
    private void resetStream()
    {
        playingFrame = null;
        cursor = 0;
        rateChangePending = false;
    }

    enum State
    {
        INIT
            {
                @Override
                State stateWhenAck(EtherdreamCommunicationThread thread)
                {
                    return thread.hasFrame() ? CHECK_STATUS : INIT;
                }

                @Override
                State stateWhenNak(EtherdreamCommunicationThread thread)
                {
                    return thread.hasFrame() ? CHECK_STATUS : INIT;
                }

                @Override
                EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread)
                {
                    return null;
                }

                @Override
                State stateWhenTimeout(EtherdreamCommunicationThread thread)
                {
                    return thread.hasFrame() ? CHECK_STATUS : INIT;
                }
            },
        CHECK_STATUS
            {
                @Override
                State stateWhenAck(EtherdreamCommunicationThread thread)
                {
                    if (!thread.hasFrame())
                    {
                        return STOP;
                    }
                    EtherdreamPlaybackState playbackState = thread.lastResponse.getStatus().getPlaybackState();
                    if (PLAYING == playbackState || PREPARED == playbackState)
                    {
                        return SEND_DATA;
                    }
                    return PREPARE_STREAM;
                }

                @Override
                State stateWhenNak(EtherdreamCommunicationThread thread)
                {
                    return STOP;
                }

                @Override
                EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread)
                {
                    return new EtherdreamPingCommand();
                }
            }, PREPARE_STREAM
        {
            @Override
            State stateWhenAck(EtherdreamCommunicationThread thread)
            {
                thread.resetStream();
                return SEND_DATA;
            }

            @Override
            State stateWhenNak(EtherdreamCommunicationThread thread)
            {
                return STOP;
            }

            @Override
            EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread)
            {
                return new EtherdreamPrepareStreamCommand();
            }
        }, STOP
        {
            @Override
            State stateWhenAck(EtherdreamCommunicationThread thread)
            {
                return INIT;
            }

            @Override
            State stateWhenNak(EtherdreamCommunicationThread thread)
            {
                return INIT;
            }

            @Override
            EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread)
            {
                return new EtherdreamStopCommand();
            }
        }, SEND_DATA
        {
            @Override
            State stateWhenAck(EtherdreamCommunicationThread thread)
            {
                if (thread.noFrameForTooLong())
                {
                    return STOP;
                }
                EtherdreamPlaybackState playbackState = thread.lastResponse.getStatus().getPlaybackState();
                if (PLAYING == playbackState)
                {
                    return SEND_DATA;
                }
                if (PREPARED == playbackState)
                {
                    // Fill the buffer up to the target before starting playback
                    return thread.isFilledForStart() ? PROJECT : SEND_DATA;
                }
                // The DAC went idle, for example after running dry
                return PREPARE_STREAM;
            }

            @Override
            State stateWhenNak(EtherdreamCommunicationThread thread)
            {
                // Should not happen while streaming. Check what state the DAC is in and take it from there.
                return thread.hasFrame() ? CHECK_STATUS : STOP;
            }

            @Override
            EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread)
            {
                return thread.generateStreamCommand();
            }
        }, PROJECT
        {
            @Override
            State stateWhenAck(EtherdreamCommunicationThread thread)
            {
                return thread.hasFrame() ? SEND_DATA : STOP;
            }

            @Override
            State stateWhenNak(EtherdreamCommunicationThread thread)
            {
                return STOP;
            }

            @Override
            EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread)
            {
                thread.playbackRate = Math.max(1, thread.targetPps);
                thread.rateChangePending = false;
                return new EtherdreamBeginPlaybackCommand(thread.playbackRate);
            }
        };

        abstract State stateWhenAck(EtherdreamCommunicationThread thread);

        abstract State stateWhenNak(EtherdreamCommunicationThread thread);

        State stateWhenTimeout(EtherdreamCommunicationThread thread)
        {
            return this;
        }

        abstract EtherdreamCommand generateMessage(EtherdreamCommunicationThread thread);
    }

}
