package io.github.endou999.waze.extension.duplex;

/**
 * Build-time configuration stubs patched directly by Morphe at compile time.
 */
public final class DuplexConfig {
    private DuplexConfig() {
    }

    /**
     * Semicolon-separated list of zones formatted as:
     * Name:lat,lon,detectRadiusMeters,nogoRadiusMeters
     */
    public static String zonesConfig() {
        return "Duplex A86 Sud:48.8022,2.1643,350,400;Duplex A86 Nord:48.8518,2.1523,350,400";
    }

    public static boolean showToast() {
        return true;
    }

    public static boolean enabled() {
        return true;
    }
}
