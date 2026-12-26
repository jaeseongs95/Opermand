#!/usr/bin/env python3
"""TEST-only artifact packaging regression; never compiles or installs FreeRDP."""
import importlib.util
import errno
import json
from pathlib import Path
import tarfile
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('builder', Path(__file__).resolve().parent / 'build_freerdp_input.py')
builder = importlib.util.module_from_spec(spec)
spec.loader.exec_module(builder)


def veridger_kind(_kind):
    return lambda cls: cls


def veridger_case(_case_ids):
    return lambda fn: fn


@veridger_kind('SEC')
class BundleModes(unittest.TestCase):
    @veridger_case('SSH_PORTAL-TC-SEC-0356')
    def test_source_umask_cannot_create_group_writable_archive(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            runtime, source = base/'runtime', base/'source'
            (runtime/'bin').mkdir(parents=True)
            (source/'overlay').mkdir(parents=True)
            (source/'overlay').chmod(0o775)
            (source/'overlay/input.c').write_text('public fixture', encoding='utf-8')
            (source/'overlay/input.c').chmod(0o777)
            (runtime/'bin/xfreerdp3').write_bytes(b'public fixture')
            (runtime/'bin/xfreerdp3').chmod(0o640)
            (runtime/'manifest.json').write_text(json.dumps({'files':[{'path':'bin/xfreerdp3','mode':0o755}]}), encoding='utf-8')
            bundle = base/'bundle.tgz'
            builder.write_bundle(bundle, runtime, source)
            with tarfile.open(bundle) as archive:
                entries = {item.name:item for item in archive}
            self.assertEqual(entries['source/overlay'].mode, 0o755)
            self.assertEqual(entries['source/overlay/input.c'].mode, 0o644)
            self.assertEqual(entries['runtime/bin/xfreerdp3'].mode, 0o755)
            self.assertEqual(entries['runtime/manifest.json'].mode, 0o644)
            self.assertTrue(all(not item.mode & 0o022 for item in entries.values()))
            probe = base / '.posix-mode-probe'
            probe.write_text('', encoding='utf-8')
            probe.chmod(0o700)
            if (probe.stat().st_mode & 0o077) == 0:
                self.assertEqual((source/'overlay').stat().st_mode & 0o777, 0o775)

    @veridger_case('SSH_PORTAL-TC-SEC-0357')
    def test_symlink_is_rejected_instead_of_followed(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            runtime, source = base/'runtime', base/'source'
            runtime.mkdir(); source.mkdir()
            (runtime/'manifest.json').write_text('{"files":[]}', encoding='utf-8')
            (source/'target').write_text('public fixture', encoding='utf-8')
            try:
                (source/'link').symlink_to('target')
            except OSError as exc:
                if getattr(exc, 'winerror', None) != 1314 and exc.errno not in (errno.EPERM, errno.ENOSYS, errno.ENOTSUP):
                    raise
                import _winapi
                real_dir = base/'real-target'
                real_dir.mkdir()
                _winapi.CreateJunction(str(real_dir), str(source/'link'))
            with self.assertRaisesRegex(RuntimeError, 'non-regular entry'):
                builder.write_bundle(base/'bundle.tgz', runtime, source)

    @veridger_case('SSH_PORTAL-TC-SEC-1007')
    def test_manifest_rejects_unsafe_modes(self):
        for unsafe_mode in (0o4755, 0o2755, 0o1755, 0o775, 0o666, -1, True):
            with self.subTest(mode=unsafe_mode):
                with tempfile.TemporaryDirectory() as tmp:
                    base = Path(tmp)
                    runtime, source = base/'runtime', base/'source'
                    (runtime/'bin').mkdir(parents=True)
                    source.mkdir()
                    (runtime/'bin/xfreerdp3').write_bytes(b'public fixture')
                    (runtime/'manifest.json').write_text(
                        json.dumps({'files': [{'path': 'bin/xfreerdp3', 'mode': unsafe_mode}]}),
                        encoding='utf-8'
                    )
                    with self.assertRaisesRegex(RuntimeError, 'unsafe mode in manifest'):
                        builder.write_bundle(base/'bundle.tgz', runtime, source)


if __name__ == '__main__':
    unittest.main()
