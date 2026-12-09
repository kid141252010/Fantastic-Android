#!/usr/bin/env python3
"""Build only the protocol-free anonymous shared-memory JNI transport.
This is a host build tool, never bundled or executed by Android.
"""
import argparse
import hashlib
import json
import pathlib
import platform
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ndk', type=pathlib.Path, required=True)
    parser.add_argument('--output', type=pathlib.Path, required=True)
    parser.add_argument('--abi', choices=('arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'), action='append')
    args = parser.parse_args()
    root = pathlib.Path(__file__).resolve().parents[1]
    source = root / 'native/apple-memory-jni/apple_memory_jni.cpp'
    host = {'Windows': 'windows-x86_64', 'Linux': 'linux-x86_64', 'Darwin': 'darwin-x86_64'}[platform.system()]
    compiler = args.ndk.resolve() / 'toolchains/llvm/prebuilt' / host / 'bin' / ('clang++.exe' if platform.system() == 'Windows' else 'clang++')
    targets = {'arm64-v8a': 'aarch64-linux-android26', 'armeabi-v7a': 'armv7a-linux-androideabi26', 'x86': 'i686-linux-android26', 'x86_64': 'x86_64-linux-android26'}
    receipts = []
    output = args.output.resolve()
    for abi in args.abi or ['arm64-v8a']:
        library = output / abi / 'libfantastic_apple_memory.so'
        library.parent.mkdir(parents=True, exist_ok=True)
        command = [str(compiler), '--target=' + targets[abi], '-std=c++17', '-O2', '-fPIC', '-shared',
                   '-Wall', '-Wextra', '-Werror', '-nostdlib++', '-Wl,--no-undefined', '-Wl,--build-id=sha1',
                   '-Wl,-z,max-page-size=16384', '-Wl,-soname,libfantastic_apple_memory.so', str(source), '-landroid', '-o', str(library)]
        subprocess.run(command, check=True)
        receipts.append({'abi': abi, 'sha256': hashlib.sha256(library.read_bytes()).hexdigest(), 'bytes': library.stat().st_size, 'command': command})
    receipt = {'source': str(source.relative_to(root)), 'sourceSha256': hashlib.sha256(source.read_bytes()).hexdigest(), 'libraries': receipts}
    # Keep receipts outside the JNI tree so packaging consumes libraries only.
    print(json.dumps(receipt, indent=2))


if __name__ == '__main__':
    main()
