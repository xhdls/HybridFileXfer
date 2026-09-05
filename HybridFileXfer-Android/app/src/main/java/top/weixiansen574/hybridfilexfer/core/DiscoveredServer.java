package top.weixiansen574.hybridfilexfer.core;

import java.util.List;

public class DiscoveredServer {
    public final String name;
    public final String platform;
    public final List<String> ips;
    public final int port;

    public DiscoveredServer(String name, String platform, List<String> ips, int port) {
        this.name = name;
        this.platform = platform;
        this.ips = ips;
        this.port = port;
    }

    @Override
    public String toString() {
        return name + " [" + platform + "] " + String.join(", ", ips) + ":" + port;
    }
}
