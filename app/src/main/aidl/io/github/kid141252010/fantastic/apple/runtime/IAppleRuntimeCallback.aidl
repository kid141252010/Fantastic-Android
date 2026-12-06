package io.github.kid141252010.fantastic.apple.runtime;

interface IAppleRuntimeCallback {
    void onRuntimeState(
        int availability,
        int login,
        int entitlement,
        int mediaCapabilityMask,
        String accountKey,
        String displayName,
        String storefront,
        long runtimeEpoch,
        String diagnostic
    );
}
