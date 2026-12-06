package com.razvan.humankey;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pulse and wrist-motion readings for one approval.
 *
 * Off-wrist detection uses every signal the watch offers:
 * - a pulse of 0 (or out of range) after the pulse was found (the D41 does this ~5 s after removal);
 * - heart-rate events flagged "no contact" (Pixel Watch);
 * - the off-body sensor, where the watch has one (Pixel Watch).
 * The accelerometer is stored at most every 40 ms (~25 Hz) whatever the hardware rate (the Pixel's is
 * much faster than the D41's 25 Hz), so the motion score and the bank's threshold mean the same on both.
 * It tells a worn watch (constant small movements) from one lying on a table (almost constant reading).
 * Listener callbacks arrive on the main thread, and all reads happen there too.
 */
final class SensorMonitor implements SensorEventListener {

    static final float MIN_BPM = 35, MAX_BPM = 200;
    private static final int RING = 1024;   // ~40 s of accelerometer at the stored ~25 Hz

    private final SensorManager sm;
    private static final long ACC_MIN_GAP_MS = 40;

    private final Sensor heart, accel, offBody;
    private boolean running;

    // pulse
    private float lastBpm = -1;
    private long lastBpmAt;
    private long firstValidAt;
    private boolean contactLost;
    private boolean offBodySeen;
    private int lastAccuracy = Integer.MIN_VALUE;
    private final List<long[]> bpm = new ArrayList<>();   // {time ms, bpm x 10}

    // accelerometer magnitude ring buffer
    private final long[] accAt = new long[RING];
    private final float[] accMag = new float[RING];
    private int accNext, accCount;

    SensorMonitor(SensorManager sm) {
        this.sm = sm;
        heart = sm.getDefaultSensor(Sensor.TYPE_HEART_RATE);
        accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor ob = null;
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            ob = sm.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT);
            if (ob == null) ob = sm.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, true);
        }
        offBody = ob;
    }

    boolean hasOffBodySensor() {
        return offBody != null;
    }

    boolean hasHeartRate() {
        return heart != null;
    }

    boolean hasAccelerometer() {
        return accel != null;
    }

    void start() {
        stop();
        lastBpm = -1;
        lastBpmAt = 0;
        firstValidAt = 0;
        contactLost = false;
        offBodySeen = false;
        lastAccuracy = Integer.MIN_VALUE;
        bpm.clear();
        accNext = 0;
        accCount = 0;
        if (heart != null) sm.registerListener(this, heart, SensorManager.SENSOR_DELAY_FASTEST);
        if (accel != null) sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME);
        if (offBody != null) sm.registerListener(this, offBody, SensorManager.SENSOR_DELAY_NORMAL);
        running = true;
    }

    void stop() {
        if (running) sm.unregisterListener(this);
        running = false;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        long now = SystemClock.elapsedRealtime();
        if (e.sensor.getType() == Sensor.TYPE_HEART_RATE) {
            float v = e.values[0];
            lastBpm = v;
            lastBpmAt = now;
            lastAccuracy = e.accuracy;
            boolean noContact = e.accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT;
            if (validBpm(v) && !noContact) {
                if (firstValidAt == 0) firstValidAt = now;
                bpm.add(new long[]{now, Math.round(v * 10)});
            } else if (firstValidAt != 0) {
                contactLost = true;   // a 0 / "no contact" after the pulse was found: the watch came off
            }
        } else if (offBody != null && e.sensor.getType() == offBody.getType()) {
            if (e.values[0] < 0.5f) offBodySeen = true;   // 0 = off the body
        } else if (e.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            int prev = (accNext - 1 + RING) % RING;
            if (accCount > 0 && now - accAt[prev] < ACC_MIN_GAP_MS) return;
            float x = e.values[0], y = e.values[1], z = e.values[2];
            accAt[accNext] = now;
            accMag[accNext] = (float) Math.sqrt(x * x + y * y + z * z);
            accNext = (accNext + 1) % RING;
            if (accCount < RING) accCount++;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        // Only the accuracy attached to each heart-rate event is used (see onSensorChanged).
    }

    static boolean validBpm(float v) {
        return v >= MIN_BPM && v <= MAX_BPM;
    }

    /** True once a believable pulse has been seen since start(). */
    boolean pulseLocked() {
        return firstValidAt != 0;
    }

    /** True if the pulse dropped to 0 at any point after it was found. */
    boolean contactLost() {
        return contactLost || offBodySeen;
    }

    /** Accuracy of the last heart-rate event (SensorManager.SENSOR_STATUS_*), for diagnostics. */
    int lastAccuracy() {
        return lastAccuracy;
    }

    float lastBpm() {
        return lastBpm;
    }

    /** Seconds since the last heart-rate event, or -1 if none yet. */
    double lastBpmAgeS() {
        return lastBpmAt == 0 ? -1 : (SystemClock.elapsedRealtime() - lastBpmAt) / 1000.0;
    }

    /** Median of valid pulse readings from the last windowMs, or -1 if there are none. */
    float medianBpm(long windowMs) {
        long from = SystemClock.elapsedRealtime() - windowMs;
        List<Long> v = new ArrayList<>();
        for (long[] s : bpm) if (s[0] >= from) v.add(s[1]);
        if (v.isEmpty()) return -1;
        Collections.sort(v);
        return v.get(v.size() / 2) / 10f;
    }

    /**
     * How much the watch moved during the last windowMs: mean absolute change in acceleration
     * magnitude between consecutive samples (m/s^2). On a table it's close to the sensor's noise
     * floor; on a wrist it's clearly higher. Returns -1 if there are too few samples.
     */
    double motionScore(long windowMs) {
        long from = SystemClock.elapsedRealtime() - windowMs;
        double sum = 0;
        int n = 0;
        float prev = Float.NaN;
        int start = (accNext - accCount + RING) % RING;
        for (int i = 0; i < accCount; i++) {
            int k = (start + i) % RING;
            if (accAt[k] < from) continue;
            if (!Float.isNaN(prev)) {
                sum += Math.abs(accMag[k] - prev);
                n++;
            }
            prev = accMag[k];
        }
        return n < 5 ? -1 : sum / n;
    }
}
