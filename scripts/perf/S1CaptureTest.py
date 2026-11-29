from pathlib import Path
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
from S1CaptureSupport import atrace_capture, capture_dexopt, dexopt_package, optional_shell
import Wp05CaptureTest as existing


class S1CaptureTest(unittest.TestCase):
    def test_defaults_never_touch_atrace_or_dexopt(self):
        with patch('S1CaptureSupport.subprocess.run') as run, tempfile.TemporaryDirectory() as directory:
            metadata = {}
            with atrace_capture(['adb', '-s', 'fixture'], Path(directory), metadata, False):
                pass
            run.assert_not_called()
            self.assertEqual('unmeasured', metadata['atrace']['status'])

    def test_atrace_starts_before_body_dumps_after_and_stops_without_certifying_coverage(self):
        with tempfile.TemporaryDirectory() as directory:
            commands = []
            def run(command, **kwargs):
                commands.append(command[3:])
                return SimpleNamespace(returncode=0, stdout='TRACE:\n# tracer: nop\n' if '--async_dump' in command else '', stderr='')
            metadata = {}
            with patch('S1CaptureSupport.subprocess.run', side_effect=run):
                with atrace_capture(['adb', '-s', 'fixture'], Path(directory), metadata, True):
                    commands.append(['LAUNCH_AND_OBSERVE'])
            self.assertEqual(['shell', 'atrace', '--async_start', '-b', '16384', '-c',
                              'gfx', 'view', 'am', 'dalvik', 'sched', 'freq', 'idle'], commands[0])
            self.assertEqual(['LAUNCH_AND_OBSERVE'], commands[1])
            self.assertEqual(['shell', 'atrace', '--async_dump'], commands[2])
            self.assertEqual(['shell', 'atrace', '--async_stop'], commands[3])
            self.assertTrue((Path(directory) / 'atrace.txt').exists())
            self.assertEqual('unmeasured', metadata['atrace']['overflow'])
            self.assertEqual('unmeasured', metadata['atrace']['thread_attribution'])

    def test_denied_trace_and_dexopt_are_unmeasured_even_with_zero_exit_status(self):
        with tempfile.TemporaryDirectory() as directory, patch('S1CaptureSupport.subprocess.run', return_value=
                SimpleNamespace(returncode=0, stdout='Permission denied', stderr='')) as run:
            metadata = {}
            with atrace_capture(['adb', '-s', 'fixture'], Path(directory), metadata, True):
                pass
            self.assertEqual('unmeasured', metadata['atrace']['status'])
            self.assertEqual('unmeasured', capture_dexopt(['adb'], Path(directory), 'dev.lumenara.tv')['status'])
            self.assertEqual(2, run.call_count)
            self.assertEqual([], list(Path(directory).iterdir()))

    def test_stop_is_attempted_when_launch_raises_or_dump_times_out(self):
        with tempfile.TemporaryDirectory() as directory:
            def run(command, **kwargs):
                if '--async_dump' in command:
                    raise subprocess.TimeoutExpired(command, 45)
                return SimpleNamespace(returncode=0, stdout='', stderr='')
            metadata = {}
            with patch('S1CaptureSupport.subprocess.run', side_effect=run) as mock:
                with self.assertRaisesRegex(RuntimeError, 'launch'):
                    with atrace_capture(['adb'], Path(directory), metadata, True):
                        raise RuntimeError('launch')
            self.assertEqual('--async_stop', mock.call_args.args[0][-1])
            self.assertEqual('unmeasured', metadata['atrace']['status'])

    def test_dexopt_only_archives_exact_package(self):
        text = ('Dexopt state:\n  [other.app]\n    path: /private/other\n  [dev.lumenara.tv]\n'
                '    path: /data/app/base.apk\n      arm: [status=speed-profile] [reason=bg-dexopt]\n'
                '  [dev.lumenara.tv.debug]\n    path: /private/debug\n')
        filtered = dexopt_package(text, 'dev.lumenara.tv')
        self.assertNotIn('private', filtered)
        self.assertNotIn('other.app', filtered)
        self.assertIn('speed-profile', filtered)
        self.assertIsNone(dexopt_package(text, 'absent'))
        with tempfile.TemporaryDirectory() as directory, patch('S1CaptureSupport.optional_shell', return_value=text):
            result = capture_dexopt(['adb'], Path(directory), 'dev.lumenara.tv')
            self.assertEqual('captured', result['status'])
            self.assertEqual(filtered, (Path(directory) / 'dexopt.txt').read_text())

    def test_optional_reads_handle_missing_adb(self):
        with patch('S1CaptureSupport.subprocess.run', side_effect=OSError):
            self.assertIsNone(optional_shell(['adb'], 'atrace', '--async_start'))

    def test_existing_capture_contract_still_holds(self):
        result = existing.Wp05CaptureTest().run_capture()
        self.assertEqual('unmeasured', result['atrace']['status'])
        self.assertEqual('unmeasured', result['dexopt']['status'])
        self.assertEqual('unmeasured', result['startup_diagnostics']['acceptance'])


if __name__ == '__main__':
    unittest.main()
