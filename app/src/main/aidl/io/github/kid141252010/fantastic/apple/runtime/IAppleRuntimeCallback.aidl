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
        long loginGeneration,
        String diagnostic
    );
    void onChallenge(long id, String kind, String title, String message, in String[] choices,
        long epoch, long generation);
    void onChallengeClosed(long id, long epoch, long generation);
    void onLoginStage(String stage, int value, long epoch, long generation, String requestId);
}
