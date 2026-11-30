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
 */

public enum EtherdreamDiscoverer implements Runnable
{
    INSTANCE;

    private static final int  PORT                  = 7654;
    private static final int  MAX_RETRY_INTERVAL_MS = 5000;
    /**
     * Devices broadcast every second: after this long without any broadcast, something is wrong.
     */
    private static final int  SILENCE_WARNING_MS    = 5000;
    private static final long SILENCE_REPEAT_NANOS  = 30_000_000_000L;
    /**
     * A known device that was silent for longer than this is reported when it's heard again.
     */
    private static final long DEVICE_SILENCE_NANOS  = 3_000_000_000L;

    private static final Map<String, Etherdream> devices = new HashMap<>();
    private static final Map<String, Long> lastHeard = new HashMap<>();

    private volatile boolean interrupted         = true;
    private          int     attemptIntervalTime = 1;

    public static void startIfYouWerent()
    {
        if (INSTANCE.interrupted)
        {
            new Thread(INSTANCE).start();
        }
    }

    public static Map<String, Etherdream> getDevices()
    {
        return devices;
    }

    public static void stop()
    {
        INSTANCE.interrupted = true;
    }

    @Override
    public void run()
    {
        interrupted = false;
        Thread.currentThread().setName("Etherdream discoverer");
        boolean bindFailureLogged = false;
        while (!interrupted)
        {
            try (DatagramSocket socket = new DatagramSocket(PORT))
            {
                // Lets the loop notice a stop request, and report when no broadcasts come in
                socket.setSoTimeout(SILENCE_WARNING_MS);
                log("Listening for Etherdream broadcasts on UDP port " + PORT + " (" + socket.getLocalSocketAddress()
                    + ")");
                bindFailureLogged = false;
                attemptIntervalTime = 1;
                listen(socket);
            }
            catch (BindException exception)
            {
                if (!bindFailureLogged)
                {
                    log("Can't listen for Etherdream broadcasts: UDP port " + PORT + " is in use, by another program "
                        + "that talks to Etherdreams, another instance of this one, or a discoverer here that is "
                        + "still stopping. Retrying every " + MAX_RETRY_INTERVAL_MS / 1000 + " s at most. "
                        + exception.getMessage());
                    bindFailureLogged = true;
                }
                attemptIntervalTime = Math.min(attemptIntervalTime * 2, MAX_RETRY_INTERVAL_MS);
            }
            catch (IOException exception)
            {
                logException(exception);
            }
            try
            {
                Thread.sleep(attemptIntervalTime);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                interrupted = true;
            }
        }
        log("Stopped listening for Etherdream broadcasts");
    }

    private void listen(DatagramSocket socket) throws IOException
    {
        long lastBroadcast      = System.nanoTime();
        long lastSilenceWarning = 0;
        while (!interrupted)
        {
            byte[]         buffer   = new byte[512];
            DatagramPacket response = new DatagramPacket(buffer, buffer.length);
            try
            {
                socket.receive(response);
            }
            catch (SocketTimeoutException timeout)
            {
                long now = System.nanoTime();
                if (now - lastSilenceWarning >= SILENCE_REPEAT_NANOS)
                {
                    lastSilenceWarning = now;
                    log("No Etherdream broadcast received for " + (now - lastBroadcast) / 1_000_000_000L + " s. "
                        + "Known devices: " + knownDevices() + ". Is the Etherdream on, on this network, and does "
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

    private static String knownDevices()
    {
        synchronized (devices)
        {
            return devices.isEmpty() ? "none" : String.join(", ", devices.keySet());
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
