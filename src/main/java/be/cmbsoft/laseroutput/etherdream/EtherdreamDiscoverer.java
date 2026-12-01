package be.cmbsoft.laseroutput.etherdream;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;

import static be.cmbsoft.laseroutput.etherdream.Etherdream.log;
import static be.cmbsoft.laseroutput.etherdream.Etherdream.logException;

/**
 * This class will listen to incoming broadcasts sent every second by the device. It will discover new devices and
 * update the status of existing devices.
 * <p>
 * It runs on its own daemon thread: nothing waits for it, and it never keeps the JVM alive.
 */

public enum EtherdreamDiscoverer implements Runnable
{
    INSTANCE;

    private static final int  PORT                  = 7654;
    private static final int  MAX_RETRY_INTERVAL_MS = 5000;
    /**
     * Devices broadcast every second: after this long without any broadcast from a device that was heard before,
     * something is wrong.
     */
    private static final int  SILENCE_WARNING_MS    = 5000;
    private static final long SILENCE_REPEAT_NANOS  = 30_000_000_000L;
    /**
     * A known device that was silent for longer than this is reported when it's heard again.
     */
    private static final long DEVICE_SILENCE_NANOS  = 3_000_000_000L;

    private static final Map<String, Etherdream> devices = new HashMap<>();
    private static final Map<String, Long> lastHeard = new HashMap<>();

    /**
     * The thread that is currently supposed to listen, null when stopped. A thread that is no longer this one
     * quits, so a restart right after a stop can't end up with two listeners.
     */
    private volatile Thread         thread;
    /**
     * The socket being listened on, closed by {@link #stop()} so the listener stops right away.
     */
    private volatile DatagramSocket socket;

    public static synchronized void startIfYouWerent()
    {
        if (INSTANCE.thread == null)
        {
            Thread listener = new Thread(INSTANCE, "Etherdream discoverer");
            listener.setDaemon(true);
            INSTANCE.thread = listener;
            listener.start();
        }
    }

    /**
     * The devices found so far. Synchronize on the returned map when using it, the discoverer adds to it.
     */
    public static Map<String, Etherdream> getDevices()
    {
        return devices;
    }

    public static synchronized void stop()
    {
        Thread listener = INSTANCE.thread;
        INSTANCE.thread = null;
        if (listener != null)
        {
            // Ends a retry wait right away
            listener.interrupt();
        }
        DatagramSocket current = INSTANCE.socket;
        if (current != null)
        {
            current.close();
        }
    }

    @Override
    public void run()
    {
        boolean bindFailureLogged   = false;
        int     attemptIntervalTime = 1;
        while (running())
        {
            try (DatagramSocket listening = new DatagramSocket(PORT))
            {
                socket = listening;
                if (!running())
                {
                    // stop() came in before the socket was published, so it couldn't close it
                    break;
                }
                // Lets the loop report when known devices stop broadcasting
                listening.setSoTimeout(SILENCE_WARNING_MS);
                log("Listening for Etherdream broadcasts on UDP port " + PORT + " (" + listening.getLocalSocketAddress()
                    + ")");
                bindFailureLogged = false;
                attemptIntervalTime = 1;
                listen(listening);
            }
            catch (BindException exception)
            {
                if (!bindFailureLogged)
                {
                    log("Can't listen for Etherdream broadcasts: UDP port " + PORT + " is in use, by another program "
                        + "that talks to Etherdreams or another instance of this one. Retrying every "
                        + MAX_RETRY_INTERVAL_MS / 1000 + " s at most. " + exception.getMessage());
                    bindFailureLogged = true;
                }
                attemptIntervalTime = Math.min(attemptIntervalTime * 2, MAX_RETRY_INTERVAL_MS);
            }
            catch (IOException exception)
            {
                // Closing the socket is how stop() ends a receive, that's not an error
                if (running())
                {
                    logException(exception);
                }
            } finally
            {
                socket = null;
            }
            if (!running())
            {
                break;
            }
            try
            {
                Thread.sleep(attemptIntervalTime);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                break;
            }
        }
        log("Stopped listening for Etherdream broadcasts");
    }

    private static boolean hasKnownDevices()
    {
        synchronized (devices)
        {
            return !devices.isEmpty();
        }
    }

    private static String knownDevices()
    {
        synchronized (devices)
        {
            return String.join(", ", devices.keySet());
        }
    }

    private boolean running()
    {
        return thread == Thread.currentThread();
    }

    private void listen(DatagramSocket listening) throws IOException
    {
        long lastBroadcast      = System.nanoTime();
        long lastSilenceWarning = 0;
        while (running())
        {
            byte[]         buffer   = new byte[512];
            DatagramPacket response = new DatagramPacket(buffer, buffer.length);
            try
            {
                listening.receive(response);
            }
            catch (SocketTimeoutException timeout)
            {
                long now = System.nanoTime();
                // Not having any Etherdream is normal, only warn when devices that were there went quiet
                if (hasKnownDevices() && now - lastSilenceWarning >= SILENCE_REPEAT_NANOS)
                {
                    lastSilenceWarning = now;
                    log("No Etherdream broadcast received for " + (now - lastBroadcast) / 1_000_000_000L + " s. "
                        + "Known devices: " + knownDevices() + ". Are they still on and on this network, and does "
                        + "the firewall let UDP port " + PORT + " in?");
                }
                continue;
            }
            long now = System.nanoTime();
            lastBroadcast = now;
            lastSilenceWarning = 0;
            if (response.getLength() < 36)
            {
                log("Ignoring a " + response.getLength() + " byte packet on port " + PORT + " from "
                    + response.getAddress() + ": too short for an Etherdream broadcast");
                continue;
            }
            handleBroadcast(response.getAddress(), buffer, now);
        }
    }

    private void handleBroadcast(InetAddress address, byte[] buffer, long now)
    {
        EtherdreamBroadcast broadcast = new EtherdreamBroadcast(buffer);
        String              mac       = broadcast.getMac();
        synchronized (devices)
        {
            Etherdream etherdream = devices.get(mac);
            Long       heard      = lastHeard.put(mac, now);
            if (etherdream == null)
            {
                log("Found an Etherdream: " + mac + " at " + address);
                devices.put(mac, new Etherdream(address, broadcast));
                log("Etherdream details:\n  " +
                    "Buffer capacity: \t\t\t" + broadcast.getBufferCapacity() +
                    "\n  Max point rate: \t\t\t" + broadcast.getMaxPointRate() +
                    "\n  Hardware revision number: " + broadcast.getHardwareRevision() +
                    "\n  Software revision number: " + broadcast.getSoftwareRevision());
            }
            else
            {
                if (heard != null && now - heard > DEVICE_SILENCE_NANOS)
                {
                    log("Etherdream " + mac + " is broadcasting again after " + (now - heard) / 1_000_000 + " ms "
                        + "of silence");
                }
                etherdream.update(broadcast);
            }
        }
    }
}
