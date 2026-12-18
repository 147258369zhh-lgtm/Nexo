package io.github.mangi.nexo.agent.model;
import android.os.SharedMemory;
import io.github.mangi.nexo.agent.model.IMnnEvents;
interface IMnnHost {
    int pid();
    String processName();
    String unavailableReason();
    long create();
    String openClProbe();
    String load(long handle, String configPath, String backend, int threads, int contextWindow, String tempDir, boolean useMmap, in int[] cpus, int nice, boolean applyPolicy);
    String generate(long handle, String runId, String requestDigest, in SharedMemory prompt, in float[] floats, in int[] ints, in int[] cpus, IMnnEvents events);
    oneway void cancel(long handle);
    void clearCancel(long handle);
    void reset(long handle);
    void unload(long handle);
    void destroy(long handle);
}
