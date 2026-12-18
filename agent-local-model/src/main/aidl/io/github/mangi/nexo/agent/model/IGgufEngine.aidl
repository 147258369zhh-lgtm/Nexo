package io.github.mangi.nexo.agent.model;
import android.os.SharedMemory;
import io.github.mangi.nexo.agent.model.IGgufEvents;

interface IGgufEngine {
    String load(String path, int contextWindow, int threads, int gpuLayers, IGgufEvents events);
    String generate(in SharedMemory prompt, in float[] floats, in int[] ints, IGgufEvents events);
    oneway void cancel();
    void clearCancel();
    void reset();
    void release();
}
