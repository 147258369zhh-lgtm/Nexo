package io.github.mangi.nexo.agent.model;
import android.os.Bundle;
import android.os.SharedMemory;
import io.github.mangi.nexo.agent.model.ILiteRtEvents;
interface ILiteRtHost {
    int pid();
    String processName();
    boolean bundleSupportsMtp(String modelPath);
    Bundle openEngine(in Bundle config);
    Bundle createConversation(String engineId, String requestId, in SharedMemory initialTurns, in Bundle config);
    Bundle generate(String conversationId, String requestId, String requestDigest, in SharedMemory prompt, in Bundle config, ILiteRtEvents events);
    oneway void cancel(String requestId);
    int tokenCount(String conversationId);
    Bundle benchmark(String conversationId);
    void closeConversation(String conversationId);
    void closeEngine(String engineId);
}

