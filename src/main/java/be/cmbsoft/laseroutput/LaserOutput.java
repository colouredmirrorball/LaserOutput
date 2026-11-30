package be.cmbsoft.laseroutput;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import be.cmbsoft.ilda.IldaFrame;
import be.cmbsoft.ilda.IldaPoint;
import be.cmbsoft.ilda.IldaRenderer;
import processing.core.PImage;
import processing.core.PVector;

/**
 * @author Florian Created on 27/01/2020
 */
public abstract class LaserOutput extends Thread
{
    public enum Mode
    {
        STATIC_FPS, STATIC_PPS
    }

    // Changed from the UI while the output thread applies them
    private final CopyOnWriteArrayList<OutputOption> options = new CopyOnWriteArrayList<>();
    private final Bounds bounds          = new Bounds();
    private       int                pps                  = 30000;
    private       boolean            paused;
    private       int                fps                  = 30;
    private       Mode               mode                 = Mode.STATIC_PPS;
    private       long               millisecondsPerFrame = 1000L / fps;
    private       int                lastFramePointCount  = 0;
    private       boolean            interrupted          = false;
    private       List<IldaPoint>    points               = new ArrayList<>();
    private       float  intensityFactor = 1;
    // Scale and shift of the image inside the bounds; changed from the UI while the output thread applies them
    private volatile float offsetX = 0;
    private volatile float offsetY = 0;
    private volatile float sizeX   = 1;
    private volatile float sizeY   = 1;
    private       PImage safetyZone      = null;
    private final    StaticDotProtection staticDotProtection  = new StaticDotProtection();
    private volatile int                 blankedDotPointCount = 0;

    protected LaserOutput()
    {
        setName("Laser output");
        // Safety first: static dot protection is on unless switched off explicitly
        options.add(OutputOption.BLANK_STATIC_DOTS);
    }

    @Override
    public void run()
    {
        while (!interrupted)
        {
            long frameStart = System.currentTimeMillis();
            try
            {
                if (!paused)
                {
                    projectImpl(points);
                    lastFramePointCount = points.size();
                }
                sleep(getSleepTime(frameStart, lastFramePointCount));
            } catch (InterruptedException exception)
            {
                interrupt();
                interrupted = true;
            }
        }
    }

    /**
     * @return the “master” intensity as a fraction: 0 is off, 1 is full power
     */
    public float getIntensity()
    {
        return intensityFactor;
    }

    /**
     * Set the “master” intensity as a fraction: 0 is off, 1 is full power. Values outside that range are clamped.
     * Point colours themselves stay 0-255; they are scaled by this factor when they're sent out.
     *
     * @param intensity fraction between 0 and 1
     */
    public void setIntensity(float intensity)
    {
        this.intensityFactor = Math.max(0f, Math.min(1f, intensity));
    }

    public float getOffsetX()
    {
        return offsetX;
    }

    public float getOffsetY()
    {
        return offsetY;
    }

    public float getSizeX()
    {
        return sizeX;
    }

    public float getSizeY()
    {
        return sizeY;
    }

    /**
     * Scales the image inside the bounds, around its centre. 0 to 1, where 1 fills the bounds; values outside that
     * range are clamped. The offset is clamped again, so a bigger image is pushed back inside the bounds.
     */
    public void setSize(float sizeX, float sizeY)
    {
        this.sizeX = Math.max(0f, Math.min(1f, sizeX));
        this.sizeY = Math.max(0f, Math.min(1f, sizeY));
        setOffset(offsetX, offsetY);
    }

    /**
     * Shifts the image inside the bounds, after it was scaled by the size. 1 is half the width or height of the
     * bounds. The image never leaves the bounds: the offset is clamped to the room the size leaves, 1 - size.
     */
    public void setOffset(float offsetX, float offsetY)
    {
        this.offsetX = clampOffset(offsetX, sizeX);
        this.offsetY = clampOffset(offsetY, sizeY);
    }

    /**
     * The offset closest to the given one that keeps an image of the given size inside the bounds.
     */
    public static float clampOffset(float offset, float size)
    {
        float room = Math.max(0f, 1f - size);
        return Math.max(-room, Math.min(room, offset));
    }

    /**
     * Returns a copy of the point with the intensity applied and its position mapped to the bounds. The original
     * point is left alone: it may still belong to a frame elsewhere in the application.
     */
    private IldaPoint transformPoint(IldaPoint point)
    {
        IldaPoint newPoint = new IldaPoint(point);

        // The safety zone is looked up at the position before mapping to the bounds
        float theIntensityFactor = intensityFactor;
        theIntensityFactor *= getSafetyZoneIntensity(point);
        int   colour = point.getColour();
        float red    = (colour >> 16) & 0xff;
        float green  = (colour >> 8) & 0xff;
        float blue   = (colour) & 0xff;
        newPoint.setColour((int) (red * theIntensityFactor), (int) (green * theIntensityFactor),
            (int) (blue * theIntensityFactor));

        /*
         * 4-points polynomial mapping algorithm courtesy of Daniele Mortari and David Arnas:
         * Mortari, D.; Arnas, D. Bijective Mapping Analysis to Extend the Theory of Functional Connections to
         * Non-Rectangular 2-Dimensional Domains. Mathematics 2020, 8, 1593. https://doi.org/10.3390/math8091593
         */
        PVector position = point.getPosition();
        PVector mapped = mapPosition(position.x, position.y);
        // Points that were already outside the frame stay on its edge instead of going beyond it
        newPoint.setPosition(Math.max(-1f, Math.min(1f, mapped.x)), Math.max(-1f, Math.min(1f, mapped.y)),
            position.z);
        return newPoint;
    }

    public int getCurrentFramePointCount()
    {
        return Optional.ofNullable(points).map(List::size).orElse(0);
    }

    public synchronized void setCurrentFrame(IldaFrame frame)
    {
        this.points = Optional.ofNullable(frame).map(IldaFrame::getPoints).orElse(Collections.emptyList());
    }

    public synchronized void setCurrentPoints(List<IldaPoint> points)
    {
        this.points = points;
    }

    public int getPps()
    {
        return pps;
    }

    public LaserOutput setPps(int pps)
    {
        this.pps = pps;
        return this;
    }

    public int getFps()
    {
        return fps;
    }

    public void setFps(int fps)
    {
        this.fps = fps;
        if (fps != 0)
        {
            millisecondsPerFrame = 1000L / fps;
        } else
        {
            paused = true;
        }
    }

    /**
     * Define a safety zone, also called beam attenuation map. The argument is an image, which will be rescaled to
     * match the output aspect ratio. The blue value of the pixels corresponding to the location of a laser point,
     * will be used to adjust the intensity of the laser at that location.
     * <p>
     * Beware! Only the intensity of the point is adjusted, not the intensity of the path to this point. If two
     * points are being displayed, one at full power outside the defined safety zone and another well inside the
     * zone, the beam will remain at full power along the path until it reaches the second point, even when the path
     * crosses the safety zone boundary.
     *
     * @param safetyZone pixel grid as a PImage where the blue channel attenuates the intensity of the laser projection
     */
    public void setSafetyZone(PImage safetyZone)
    {
        this.safetyZone = safetyZone;
    }

    /**
     * The settings of the static dot protection, used when the {@link OutputOption#BLANK_STATIC_DOTS} option is on.
     */
    public StaticDotProtection getStaticDotProtection()
    {
        return staticDotProtection;
    }

    /**
     * @return how many points the static dot protection blanked in the frame that was sent last; 0 when it's off
     */
    public int getBlankedDotPointCount()
    {
        return blankedDotPointCount;
    }

    protected abstract void projectImpl(List<IldaPoint> points);

    public void project(List<IldaPoint> points)
    {
        this.points = points;
    }

    public void project(IldaFrame frame)
    {
        Optional.ofNullable(frame).ifPresent(f -> this.points = frame.getPoints());
    }

    public void project(IldaRenderer renderer)
    {
        if (!interrupted)
        {
            Optional.ofNullable(renderer)
                .map(IldaRenderer::getCurrentFrame)
                .ifPresent(frame -> this.points = frame.getPoints());
//            projectImpl(points);
        }
    }

    public Mode getMode()
    {
        return mode;
    }

    public LaserOutput setMode(Mode mode)
    {
        this.mode = mode;
        return this;
    }

    /**
     * Switches an option on. Options that are already on stay on once (switching INVERT_X on twice doesn't undo it).
     */
    public void option(OutputOption option)
    {
        setOption(option, true);
    }

    public void setOption(OutputOption option, boolean enabled)
    {
        if (enabled)
        {
            options.addIfAbsent(option);
        }
        else
        {
            options.remove(option);
        }
    }

    public boolean hasOption(OutputOption option)
    {
        return options.contains(option);
    }

    public void halt()
    {
        interrupted = true;
    }

    /**
     * This method sends an empty frame, which can be useful to disable output.
     */
    public void sendEmptyFrame()
    {
        projectImpl(Collections.emptyList());
    }

    public abstract boolean isConnected();

    /**
     * The Bounds, or Boundaries, are four vectors that define the quadrilateral figure in which projection occurs.
     * Note that the figure does not need to be regular (rectangular): the image geometry will be transformed
     * accordingly. Only polygons with 4 corners are supported at this moment.
     *
     * @return object containing the corners of the output shape
     */
    public Bounds getBounds()
    {
        return bounds;
    }

    /**
     * @param frameStart          time in milliseconds at which the current frame started being processed
     * @param lastFramePointCount amount of points in the frame that was just sent
     * @return how long to sleep (in milliseconds) so the next frame starts on time
     */
    private long getSleepTime(long frameStart, int lastFramePointCount)
    {
        long elapsed = System.currentTimeMillis() - frameStart;
        switch (mode)
        {
            case STATIC_FPS:
                return Math.max(0, millisecondsPerFrame - elapsed);
            case STATIC_PPS:
                // points / pps is in seconds: convert to milliseconds before dividing to avoid truncating to 0
                long allottedFrameDuration =
                    lastFramePointCount == 0 || pps <= 0 ? 33 : (lastFramePointCount * 1000L) / pps;
                return Math.max(0, allottedFrameDuration - elapsed);
            default:
                throw new IllegalStateException("Unexpected value: " + mode);
        }
    }

    private float getSafetyZoneIntensity(IldaPoint point)
    {
        return safetyZone == null ? 1f : (safetyZone.get((int) ((point.getX() + 1) * (safetyZone.width - 1) / 2),
            (int) ((-point.getY() + 1) * (safetyZone.height - 1) / 2)) & 0xff) / 255f;
    }

    /**
     * Prepares points for sending: applies the output options, the intensity and the bounds. Works on copies, so the
     * points passed in are never modified. That matters because the output thread calls this again for the same
     * points until a new frame arrives, and because those points can still be in use elsewhere (for example in a
     * preview).
     */
    protected List<IldaPoint> transform(List<IldaPoint> points)
    {
        for (OutputOption option: options)
        {
            points = option.transform(points);
        }
        List<IldaPoint> output = new ArrayList<>(points.size());
        for (IldaPoint point: points)
        {
            output.add(transformPoint(point));
        }
        // Last, so it sees the points as they're sent: bounds can squeeze points together, intensity can switch
        // them off. The points are copies, so blanking them here doesn't affect the frame elsewhere.
        blankedDotPointCount =
            options.contains(OutputOption.BLANK_STATIC_DOTS) ? staticDotProtection.apply(output) : 0;
        return output;
    }

    private float calculateMapX(float a, float b)
    {
        return calculateMap(a, b, bounds.xk);
    }

    private float calculateMapY(float a, float b)
    {
        return calculateMap(a, b, bounds.yk);
    }

    private float calculateMap(float a, float b, float[] xyk)
    {
        float sum = 0;
        for (int k = 0; k < 4; k++)
        {
            sum += xyk[k] * fk(a, b, k);
        }
        return sum;
    }

    private float fk(float a, float b, int k)
    {
        return switch (k)
        {
            case 0 -> (1 - a - b + a * b) * 0.25f;
            case 1 -> (1 + a - b - a * b) * 0.25f;
            case 2 -> (1 + a + b + a * b) * 0.25f;
            case 3 -> (1 - a + b - a * b) * 0.25f;
            default -> throw new IllegalArgumentException();
        };
    }

    /**
     * Where a position (-1 to 1, Y up) ends up when it's sent: scaled by the size, shifted by the offset and mapped
     * to the bounds.
     */
    public PVector mapPosition(float x, float y)
    {
        float a = x * sizeX + offsetX;
        float b = y * sizeY + offsetY;
        return new PVector(calculateMapX(a, b), calculateMapY(a, b));
    }

}
