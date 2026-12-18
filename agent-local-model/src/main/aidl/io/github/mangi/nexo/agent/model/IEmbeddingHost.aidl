package io.github.mangi.nexo.agent.model;
interface IEmbeddingHost {
    int pid();
    String processName();
    int initialize(String modelPath, String cachePath, String backend, int cpuThreads);
    float[] compute(String requestId, String requestDigest, String modelId, String modelSha256, String modelPath, String cachePath, String backend, int cpuThreads, String text);
    void closeEngine();
}
