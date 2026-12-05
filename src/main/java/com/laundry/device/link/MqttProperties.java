package com.laundry.device.link;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.ToString;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** app.mqtt.*: phiên của backend trên EMQX của cửa hàng. */
@ConfigurationProperties(prefix = "app.mqtt")
@Getter
@EqualsAndHashCode
@ToString
public final class MqttProperties {
    private final boolean enabled;
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final int deviceTlsPort;
    private final long keepaliveMs;
    private final int timeDivisor;

    public MqttProperties(boolean enabled, String host, int port, String username, String password, int deviceTlsPort, long keepaliveMs, int timeDivisor) {
        this.enabled = enabled;
        this.host = host;
        this.port = port;
        this.username = username;
        this.password = password;
        this.deviceTlsPort = deviceTlsPort;
        this.keepaliveMs = keepaliveMs;
        this.timeDivisor = timeDivisor;
    }

    public String brokerUrl() {
        return "tcp://" + host + ":" + port;
    }

    public int effectiveTimeDivisor() {
        return Math.max(1, Math.min(60, timeDivisor));
    }
}
