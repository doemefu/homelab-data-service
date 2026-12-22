package ch.furchert.homelab.data.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.Map;

/**
 * {@code netmon.*} settings (docs/060 §4.1).
 *
 * @param collectors per-collector kill switches, keyed by collector name ({@code netmon.collectors.<name>.enabled})
 */
@ConfigurationProperties("netmon")
public record NetmonProperties(Map<String, Collector> collectors) {

    public NetmonProperties {
        collectors = collectors == null ? Map.of() : Map.copyOf(collectors);
    }

    /** A collector without an explicit entry is enabled (docs/060 §4.1 default {@code true}). */
    public boolean isEnabled(String collector) {
        Collector toggle = collectors.get(collector);
        return toggle == null || toggle.enabled();
    }

    public record Collector(@DefaultValue("true") boolean enabled) {
    }
}
