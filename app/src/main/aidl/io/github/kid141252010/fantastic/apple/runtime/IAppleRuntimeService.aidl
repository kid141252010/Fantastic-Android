package io.github.kid141252010.fantastic.apple.runtime;
import io.github.kid141252010.fantastic.apple.runtime.IAppleRuntimeCallback;

interface IAppleRuntimeService {
    void registerCallback(IAppleRuntimeCallback callback);
    void unregisterCallback(IAppleRuntimeCallback callback);
    void probe();
    void logout();
    int getRuntimeState();
    String openLease(String consumer);
    void closeLease(String leaseId);
}
