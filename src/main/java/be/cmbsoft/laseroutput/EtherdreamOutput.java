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
            target = devices.values()
                            .stream()
                            .filter(dream -> alias == null || dream.getBroadcast().getMac().endsWith(alias))
                            .findFirst();
        }
        target.ifPresent(etherdream -> etherdream.project(transform(points), getPps()));
    }

    @Override
    public void halt()
    {
        devices.values().forEach(Etherdream::stop);
        EtherdreamDiscoverer.stop();
        super.halt();
    }

    @Override
    public boolean isConnected()
    {
        return alias == null ? !devices.isEmpty() :
            Optional.ofNullable(devices.get(alias)).map(device -> !device.stale()).orElse(false);
    }

    public int getDetectedDevicesAmount()
    {
        return devices.size();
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

    public Collection<Etherdream> getDetectedDevices()
    {
        return devices.values();
    }

}
