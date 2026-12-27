#!/usr/bin/env python3
"""TEST/Cloud Linux private build; never installs to the host. See native README."""
import argparse
import hashlib
import importlib.util
import json
import pathlib
import platform
import shutil
import subprocess
import tarfile
import urllib.request

PIN = '97eff6ddfbbfaa8e42a126d362686bd001ff8bdc'
ARCHIVE_SHA = 'e99ebb8bbdd2608fd54fcc8b15c510f89dbc05b166c48339d1b1edea0b30f3c8'
IMAGE = 'ubuntu@sha256:fe81560990fae86dc4743202b2cb4d3df98d0bcf949173cecef15ce1127ef852'


def sha(path):
    with open(path, 'rb') as fh:
        digest = hashlib.file_digest(fh, 'sha256').hexdigest()
    return digest


def write_bundle(destination, runtime, notices):
    """Archive permissions are a release contract, independent of source umask."""
    for root in (runtime, notices):
        if root.is_symlink() or (hasattr(root, 'is_junction') and root.is_junction()):
            raise RuntimeError('non-regular entry in private bundle')
        for p in root.rglob('*'):
            if p.is_symlink() or (hasattr(p, 'is_junction') and p.is_junction()):
                raise RuntimeError('non-regular entry in private bundle')
    modes = {}
    for item in json.loads((runtime / 'manifest.json').read_text(encoding='utf-8'))['files']:
        mode = item['mode']
        if isinstance(mode, bool) or not isinstance(mode, int) or (mode & ~0o777) != 0 or (mode & 0o022) != 0:
            raise RuntimeError(f"unsafe mode in manifest for {item.get('path')}: {mode!r}")
        modes[item['path']] = mode

    def metadata(member):
        if member.isdir():
            member.mode = 0o755
        elif member.isreg():
            if member.name.startswith('runtime/') and member.name != 'runtime/manifest.json':
                member.mode = modes[member.name.removeprefix('runtime/')]
            else:
                member.mode = 0o644
        else:
            raise RuntimeError('non-regular entry in private bundle')
        member.uid = member.gid = 0
        member.uname = member.gname = 'root'
        return member

    with tarfile.open(destination, 'w:gz', dereference=False) as tf:
        tf.add(runtime, arcname='runtime', filter=metadata)
        tf.add(notices, arcname='source', filter=metadata)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--output', required=True)
    ap.add_argument('--archive', help='Optional exact pinned archive (still hash checked)')
    args = ap.parse_args()
    required_tools = ('cmake', 'ninja', 'cc', 'ldd', 'readelf', 'dpkg-query')
    missing_tools = [tool for tool in required_tools if shutil.which(tool) is None]
    if missing_tools:
        ap.error(
            'Build and protocol tests require the approved Linux ELF build toolchain '
            f'(missing: {", ".join(missing_tools)})'
        )
    out = pathlib.Path(args.output).resolve()
    out.mkdir(parents=True, exist_ok=False)
    overlay = pathlib.Path(__file__).resolve().parent

    def run(argv, log_name, timeout=900, **kw):
        with (out / log_name).open('wb') as f:
            r = subprocess.run([str(x) for x in argv], stdout=f, stderr=subprocess.STDOUT, timeout=timeout, **kw)
        if r.returncode:
            raise RuntimeError(f'{log_name}: exit {r.returncode}')

    archive = out / 'upstream.tar.gz'
    if args.archive:
        shutil.copyfile(args.archive, archive)
    else:
        urllib.request.urlretrieve('https://codeload.github.com/FreeRDP/FreeRDP/tar.gz/' + PIN, archive)
    if sha(archive) != ARCHIVE_SHA:
        raise RuntimeError('upstream archive hash mismatch')
    with tarfile.open(archive) as tf:
        tf.extractall(out, filter='data')
    source = out / ('FreeRDP-' + PIN)
    spec = importlib.util.spec_from_file_location('apply_agni', overlay / 'apply_patch.py')
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    digest = mod.apply(source, out / 'freerdp-input.patch')
    build = out / 'build'
    options = [
        '-DCMAKE_BUILD_TYPE=Release', '-DCMAKE_INSTALL_PREFIX=/private',
        '-DCMAKE_INSTALL_LIBDIR=lib', '-DCMAKE_INSTALL_RPATH=$ORIGIN/../lib;$ORIGIN',
        '-DCMAKE_BUILD_WITH_INSTALL_RPATH=ON', '-DBUILD_SHARED_LIBS=ON',
        '-DWITH_X11=ON', '-DWITH_CLIENT_SDL=OFF', '-DWITH_WAYLAND=OFF',
        '-DWITH_SERVER=OFF', '-DWITH_SAMPLE=OFF', '-DBUILD_TESTING=OFF',
        '-DWITH_FFMPEG=OFF', '-DWITH_SWSCALE=OFF', '-DWITH_OPENH264=OFF',
        '-DWITH_ALSA=OFF', '-DWITH_PULSE=OFF', '-DWITH_CUPS=OFF', '-DWITH_PCSC=OFF',
        '-DWITH_FUSE=OFF', '-DWITH_JPEG=ON', '-DWITH_KRB5=OFF', '-DWITH_PKCS11=OFF',
        '-DWITH_GSSAPI=OFF', '-DWITH_SMARTCARD_EMULATE=OFF', '-DWITH_URBDRC=OFF',
        '-DWITH_MANPAGES=OFF', '-DWITH_WINPR_TOOLS=OFF', '-DWITH_AAD=OFF',
        '-DWITH_CHANNELS=ON', '-DWITH_CLIENT_CHANNELS=ON', '-DWITH_SERVER_CHANNELS=OFF',
        '-DCHANNEL_URBDRC=OFF', '-DCHANNEL_TSMF=OFF', '-DWITH_CLANG_FORMAT=OFF',
        '-DWITH_SSE2=ON', '-DWITH_NATIVE_SSPI=OFF',
    ]
    run(['cmake', '-S', source, '-B', build, '-G', 'Ninja'] + options, 'configure.log', 180)
    run(['cmake', '--build', build, '--parallel', '1', '--target', 'xfreerdp'], 'compile.log', 900)
    # Tests use the exact engine compiled into the client, no RDP/credentials required.
    test_binary = out / 'agni-test'
    run(
        [
            'cc', '-std=c11', '-O1', '-g', '-Wall', '-Wextra', '-Werror',
            '-fsanitize=address,undefined',
            '-fno-omit-frame-pointer', '-Wl,--wrap=send',
            '-I', overlay, overlay / 'test_agni.c', overlay / 'agni.c', '-o', test_binary,
        ],
        'protocol-compile.log',
        60,
    )
    run([test_binary], 'protocol-test.log', 30)
    runtime = out / 'runtime'
    (runtime / 'bin').mkdir(parents=True)
    (runtime / 'lib').mkdir()
    executable = runtime / 'bin/xfreerdp3'
    shutil.copyfile(build / 'client/X11/xfreerdp', executable)
    executable.chmod(0o755)
    # Carry only the three privately built library families, including SONAME aliases.
    for family in ('libfreerdp3.so*', 'libfreerdp-client3.so*', 'libwinpr3.so*'):
        found = list(build.rglob(family))
        if not found:
            raise RuntimeError('missing private runtime library ' + family)
        for lib in found:
            target = runtime / 'lib' / lib.name
            if target.exists() and sha(target) != sha(lib):
                raise RuntimeError('library collision')
            shutil.copyfile(lib, target)
            target.chmod(0o644)
    run([executable, '/opermand-input-capabilities'], 'capabilities.json', 10, env={'PATH': '/usr/bin:/bin', 'HOME': '/nonexistent'})
    capabilities = json.loads((out / 'capabilities.json').read_text(encoding='utf-8'))
    if capabilities != {'protocol': 'opermand-native-input/1', 'upstreamCommit': PIN, 'patchDigest': digest}:
        raise RuntimeError('capability mismatch')
    run(['ldd', executable], 'ldd.txt', 10)
    linked = (out / 'ldd.txt').read_text(encoding='utf-8')
    if 'not found' in linked:
        raise RuntimeError('missing runtime library')
    for name in ('libfreerdp3.so.3', 'libfreerdp-client3.so.3', 'libwinpr3.so.3'):
        line = next((line for line in linked.splitlines() if line.strip().startswith(name + ' => ')), '')
        linked_path = line.split(' => ', 1)[-1].split(' (', 1)[0]
        if pathlib.Path(linked_path).resolve() != (runtime / 'lib' / name).resolve():
            raise RuntimeError('private RPATH not used: ' + name)
    run(['readelf', '-d', executable], 'readelf.txt', 10)
    (runtime / 'licenses').mkdir()
    shutil.copyfile(source / 'LICENSE', runtime / 'licenses/FreeRDP-LICENSE')
    if (source / 'NOTICE').exists():
        shutil.copyfile(source / 'NOTICE', runtime / 'licenses/FreeRDP-NOTICE')
    files = []
    for p in sorted(runtime.rglob('*')):
        if p.is_symlink():
            raise RuntimeError('symlink in bundle')
        if p.is_file():
            files.append({
                'path': p.relative_to(runtime).as_posix(),
                'size': p.stat().st_size,
                'sha256': sha(p),
                'mode': p.stat().st_mode & 0o777,
            })
    manifest = {
        'format': 'portal.freerdp-native.v1',
        'upstreamVersion': '3.32.2',
        'upstreamCommit': PIN,
        'patchSha256': digest,
        'executable': 'bin/xfreerdp3',
        'files': files,
    }
    (runtime / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')
    notices = out / 'source'
    notices.mkdir()
    shutil.copyfile(out / 'freerdp-input.patch', notices / 'freerdp-input.patch')
    shutil.copyfile(archive, notices / 'upstream.tar.gz')
    shutil.copyfile(source / 'LICENSE', notices / 'LICENSE-FreeRDP')
    if (source / 'NOTICE').exists():
        shutil.copyfile(source / 'NOTICE', notices / 'NOTICE-FreeRDP')
    shutil.copyfile(__file__, notices / 'build_freerdp_input.py')
    shutil.copytree(overlay, notices / 'overlay', ignore=shutil.ignore_patterns('__pycache__'))
    (notices / 'build.json').write_text(
        json.dumps(
            {
                'upstreamArchiveSha256': ARCHIVE_SHA,
                'baseImage': IMAGE,
                'options': options,
                'command': ['cmake', '--build', 'build', '--parallel', '1', '--target', 'xfreerdp'],
                'host': platform.platform(),
                'architecture': platform.machine(),
            },
            indent=2,
        )
        + '\n',
        encoding='utf-8',
    )
    shutil.copyfile(build / 'CMakeCache.txt', notices / 'CMakeCache.txt')
    run(['cc', '--version'], 'compiler.txt', 10)
    run(['dpkg-query', '-W'], 'build-packages.txt', 10)
    for log_file in ('compiler.txt', 'build-packages.txt', 'ldd.txt', 'readelf.txt', 'capabilities.json', 'protocol-test.log'):
        shutil.copyfile(out / log_file, notices / log_file)
    write_bundle(out / 'freerdp-input-v1-linux-x64.tgz', runtime, notices)
    print(
        json.dumps(
            {
                'patchSha256': digest,
                'executableSha256': sha(executable),
                'bundleSha256': sha(out / 'freerdp-input-v1-linux-x64.tgz'),
                'protocolTests': 'passed',
            }
        )
    )


if __name__ == '__main__':
    main()
