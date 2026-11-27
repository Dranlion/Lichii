package dev.nxnative.android;

import android.content.Context;
import android.os.BatteryManager;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lichii RM: the overlay's live hardware readings (Overlay.tick, twice a second while the overlay shows them): each CPU cluster's current clock, the GPU's clock and
 * load, the hottest CPU, GPU and skin sensors, and the power the phone draws. Everything comes from sysfs and BatteryManager, which an app may read on most phones; a
 * path the kernel or SELinux keeps closed is tried once and then left out, so an item shows what this phone allows and nothing else.
 */
final class HwMonitor {
    private static final class Zone { File temp; String type; }

    private final BatteryManager battery;
    private List<File> cpuClocks;            // policy*/scaling_cur_freq, main cluster (most cores) first
    private File gpuClock, gpuBusy;          // the first readable of the known kgsl paths, or null
    private List<Zone> cpuZones, gpuZones, skinZones;
    private boolean gpuLooked;

    HwMonitor(Context c) { battery = c.getSystemService(BatteryManager.class); }

    private static String read(File f) {
        try { return new String(Files.readAllBytes(f.toPath()), StandardCharsets.US_ASCII).trim(); }
        catch (IOException | RuntimeException e) { return null; }
    }

    private static long readLong(File f) {
        String s = f != null ? read(f) : null;
        if (s == null) return -1;
        try { return Long.parseLong(s.split("\\s+")[0]); } catch (NumberFormatException e) { return -1; }
    }

    private static File firstReadable(String... paths) {
        for (String p : paths) {
            File f = new File(p);
            if (readLong(f) >= 0) return f;
        }
        return null;
    }

    private void findCpu() {
        cpuClocks = new ArrayList<>();
        File[] ps = new File("/sys/devices/system/cpu/cpufreq").listFiles((d, n) -> n.startsWith("policy"));
        if (ps == null) return;
        List<long[]> order = new ArrayList<>();   // {cores, max, index}
        for (int i = 0; i < ps.length; i++) {
            String rel = read(new File(ps[i], "related_cpus"));
            long cores = rel == null ? 1 : rel.split("\\s+").length;
            order.add(new long[] {cores, readLong(new File(ps[i], "cpuinfo_max_freq")), i});
        }
        order.sort((a, b) -> a[0] != b[0] ? Long.compare(b[0], a[0]) : Long.compare(a[1], b[1]));
        for (long[] o : order) {
            File f = new File(ps[(int) o[2]], "scaling_cur_freq");
            if (readLong(f) > 0) cpuClocks.add(f);
        }
    }

    private void findGpu() {
        gpuLooked = true;
        gpuClock = firstReadable("/sys/class/kgsl/kgsl-3d0/devfreq/cur_freq", "/sys/class/kgsl/kgsl-3d0/gpuclk",
                "/sys/class/kgsl/kgsl-3d0/clock_mhz");
        gpuBusy = firstReadable("/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage", "/sys/class/kgsl/kgsl-3d0/devfreq/gpu_load");
    }

    private void findZones() {
        cpuZones = new ArrayList<>(); gpuZones = new ArrayList<>(); skinZones = new ArrayList<>();
        File[] zs = new File("/sys/class/thermal").listFiles((d, n) -> n.startsWith("thermal_zone"));
        if (zs == null) return;
        for (File z : zs) {
            String type = read(new File(z, "type"));
            File temp = new File(z, "temp");
            if (type == null || readLong(temp) == -1) continue;
            Zone zone = new Zone(); zone.temp = temp; zone.type = type.toLowerCase(Locale.ROOT);
            if (zone.type.startsWith("cpu") || zone.type.contains("cpuss") || zone.type.contains("apc")) cpuZones.add(zone);
            else if (zone.type.startsWith("gpu")) gpuZones.add(zone);
            else if (zone.type.contains("skin") || zone.type.contains("xo-therm") || zone.type.contains("quiet-therm") || zone.type.contains("shell")) skinZones.add(zone);
        }
    }

    /** The hottest readable sensor of a group in °C, NaN when none reads (sysfs gives millidegrees, some kernels degrees) */
    private static float hottest(List<Zone> zones) {
        float best = Float.NaN;
        for (Zone z : zones) {
            long v = readLong(z.temp);
            if (v == -1) continue;
            float c = v > 1000 || v < -1000 ? v / 1000f : v;
            if (c < -40 || c > 150) continue;
            if (Float.isNaN(best) || c > best) best = c;
        }
        return best;
    }

    private static void line(StringBuilder s, String t) { if (t != null && !t.isEmpty()) s.append(s.length() > 0 ? "\n" : "").append(t); }

    /** "CPU 4.0 4.2 GHz" (current clock per cluster, main first), "GPU 1.2 GHz 87%"; null when nothing reads */
    String clocks() {
        if (cpuClocks == null) findCpu();
        if (!gpuLooked) findGpu();
        StringBuilder s = new StringBuilder();
        StringBuilder cpu = new StringBuilder();
        for (File f : cpuClocks) {
            long khz = readLong(f);
            if (khz > 0) cpu.append(cpu.length() > 0 ? " " : "").append(String.format(Locale.ROOT, "%.1f", khz / 1e6));
        }
        if (cpu.length() > 0) line(s, "CPU " + cpu + " GHz");
        long hz = readLong(gpuClock), busy = readLong(gpuBusy);
        if (hz > 0 || busy >= 0) {
            // cur_freq and gpuclk give Hz, clock_mhz MHz
            double ghz = hz <= 0 ? -1 : hz > 10_000_000 ? hz / 1e9 : hz / 1e3;
            line(s, "GPU" + (ghz > 0 ? String.format(Locale.ROOT, " %.2f GHz", ghz) : "") + (busy >= 0 ? " " + Math.min(busy, 100) + "%" : ""));
        }
        return s.length() > 0 ? s.toString() : null;
    }

    /** "CPU 61° GPU 55°" and "Skin 39°"; null when no sensor reads */
    String temps() {
        if (cpuZones == null) findZones();
        float cpu = hottest(cpuZones), gpu = hottest(gpuZones), skin = hottest(skinZones);
        StringBuilder s = new StringBuilder();
        StringBuilder soc = new StringBuilder();
        if (!Float.isNaN(cpu)) soc.append(String.format(Locale.ROOT, "CPU %.0f°", cpu));
        if (!Float.isNaN(gpu)) soc.append(soc.length() > 0 ? " " : "").append(String.format(Locale.ROOT, "GPU %.0f°", gpu));
        line(s, soc.toString());
        if (!Float.isNaN(skin)) line(s, String.format(Locale.ROOT, "Skin %.0f°", skin));
        return s.length() > 0 ? s.toString() : null;
    }

    /** The power the phone draws from (or puts into) its battery, "7.4 W"; null when the current does not read. voltageMv from the battery broadcast */
    String power(int voltageMv) {
        if (battery == null || voltageMv <= 0) return null;
        long ua = battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        if (ua == Long.MIN_VALUE || ua == 0) return null;
        // Microamps on most phones, milliamps on some: a value under 20 A read as mA would be far too small
        double amps = Math.abs(ua) > 20_000 ? Math.abs(ua) / 1e6 : Math.abs(ua) / 1e3;
        return String.format(Locale.ROOT, "%.1f W", amps * voltageMv / 1000.0);
    }
}
