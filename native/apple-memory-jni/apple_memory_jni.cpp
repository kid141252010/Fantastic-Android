// SPDX-License-Identifier: AGPL-3.0-only
// Fantastic-Android anonymous shared-memory transport, 2026-12-09.
#include <jni.h>
#include <android/sharedmem.h>
#include <sys/mman.h>
#include <unistd.h>
#include <cstdint>

// Pure anonymous shared-buffer transport. No Apple protocol, account or crypto code.
static void fail(JNIEnv* env) {
    env->ThrowNew(env->FindClass("java/io/IOException"), "apple_shared_memory_failed");
}
extern "C" JNIEXPORT jint JNICALL
Java_io_github_kid141252010_fantastic_apple_runtime_AppleSharedMemoryNative_allocate(JNIEnv* env, jobject, jint size) {
    if (size <= 0 || size > 64 * 1024 * 1024) { fail(env); return -1; }
    const int fd = ASharedMemory_create("fantastic-ciphertext", static_cast<size_t>(size));
    if (fd < 0) { fail(env); return -1; }
    if (ASharedMemory_setProt(fd, PROT_READ | PROT_WRITE) != 0) { close(fd); fail(env); return -1; }
    return fd;
}
extern "C" JNIEXPORT jobject JNICALL
Java_io_github_kid141252010_fantastic_apple_runtime_AppleSharedMemoryNative_map(JNIEnv* env, jobject, jint fd, jint size) {
    if (fd < 0 || size <= 0 || size > 64 * 1024 * 1024 || ASharedMemory_getSize(fd) != static_cast<size_t>(size)) {
        fail(env); return nullptr;
    }
    void* address = mmap(nullptr, static_cast<size_t>(size), PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (address == MAP_FAILED) { fail(env); return nullptr; }
    jobject buffer = env->NewDirectByteBuffer(address, size);
    if (buffer == nullptr) munmap(address, static_cast<size_t>(size));
    return buffer;
}
extern "C" JNIEXPORT void JNICALL
Java_io_github_kid141252010_fantastic_apple_runtime_AppleSharedMemoryNative_unmap(JNIEnv* env, jobject, jobject buffer) {
    void* address = env->GetDirectBufferAddress(buffer);
    const jlong size = env->GetDirectBufferCapacity(buffer);
    if (address == nullptr || size <= 0 || size > 64 * 1024 * 1024 || munmap(address, static_cast<size_t>(size)) != 0) fail(env);
}
