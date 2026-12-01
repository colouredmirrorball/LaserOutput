package be.cmbsoft.laseroutput;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import be.cmbsoft.ilda.IldaPoint;
import be.cmbsoft.laseroutput.etherdream.Etherdream;
import be.cmbsoft.laseroutput.etherdream.EtherdreamDiscoverer;

public class EtherdreamOutput extends LaserOutput
{

    private final Map<String, Etherdream> devices;
    private       String                  alias;

    public EtherdreamOutput()
    {
        EtherdreamDiscoverer.startIfYouWerent();
        devices = EtherdreamDiscoverer.getDevices();
        setName("Etherdream output thread");
        start();
    }

    @Override
    public void projectImpl(List<IldaPoint> points)
    {
        Optional<Etherdream> target;
        synchronized (devices)
        {
            devices.entrySet().removeIf(entry -> entry.getValue().connectionFailed());
            target = findTarget();
        }
        target.ifPresent(etherdream -> etherdream.project(transform(points), getPps()));
    }

    private Optional<Etherdream> findTarget()
    {
        return devices.values()
                      .stream()
                      .filter(dream -> alias == null || dream.getBroadcast().getMac().endsWith(alias))
                      .findFirst();
    }

    /**
     * How far ahead of the laser the stream to the Etherdream runs, in milliseconds, or -1 when it isn't playing.
     * It adjusts itself to the network and this machine.
     */
    public int getLatency()
    {
        synchronized (devices)
        {
            return findTarget().map(Etherdream::getLatency).orElse(-1);
        }
    }

    @Override
    public void halt()
    {
        synchronized (devices)
        {
            devices.values().forEach(Etherdream::stop);
        }
        EtherdreamDiscoverer.stop();
        super.halt();
    }

    @Override
    public boolean isConnected()
    {
        synchronized (devices)
        {
            return alias == null ? !devices.isEmpty()
                : Optional.ofNullable(devices.get(alias)).map(device -> !device.stale()).orElse(false);
        }
    }

    public int getDetectedDevicesAmount()
    {
        synchronized (devices)
        {
            return devices.size();
        }
    }

    public String getAlias()
    {
        return alias;
    }

    public EtherdreamOutput setAlias(String alias)
    {
        this.alias = alias;
        setName("Etherdream output thread for " + alias);
        return this;
    }

    /**
     * A snapshot: the discoverer keeps adding devices on its own thread.
     */
    public Collection<Etherdream> getDetectedDevices()
    {
        synchronized (devices)
        {
            return List.copyOf(devices.values());
        }
    }

}
