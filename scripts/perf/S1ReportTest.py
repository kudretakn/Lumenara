import json
from pathlib import Path
import tempfile
import unittest
from S1Report import startup_diagnostics
from wp05_report import frame_summary, perf_events, report


class S1ReportTest(unittest.TestCase):
    def test_same_run_durations_are_not_subtracted_from_process_ages(self):
        logs = ('startup_hub_recent_ready process_ms=700 uptime_ms=1700 mono_ns=1700000000 tid=2 ms=600\n'
                'startup_hub_resume_ready process_ms=710 uptime_ms=1710 mono_ns=1710000000 tid=3 ms=590\n'
                'startup_hub_shell_first_draw process_ms=1425 uptime_ms=2425 draw_ns=2425000000 frame_vsync_ns=2400000000\n'
                'startup_hub_shelves_draw process_ms=2430 uptime_ms=3430 draw_ns=3430000000 frame_vsync_ns=3400000000\n')
        result = startup_diagnostics(logs, perf_events(logs))
        self.assertEqual(700, result['timeline'][0]['process_ms'])
        self.assertEqual(600, result['timeline'][0]['ms'])
        self.assertEqual(1005, result['draw_stage_gaps'][0]['wall_ms'])
        self.assertEqual('unmeasured', result['attribution']['main_running_runnable'])

    def test_phase_cpu_keeps_verified_ticks_real_endpoint_and_failure_separate_from_cpu15(self):
        logs = ('startup_cpu_phase process_ms=15020 uptime_ms=16020 mono_ns=16020000000 tid=2 phase=15s '
                'status=measured user_ticks=250 system_ticks=125 birth_ticks=1000 ticks_per_second=100 '
                'read_begin_uptime_ms=16018 read_end_uptime_ms=16019 '
                'read_begin_elapsed_ms=25018 read_end_elapsed_ms=25019\n'
                'startup_cpu_phase process_ms=1400 phase=shell status=unmeasured reason=counter_unavailable\n')
        result = startup_diagnostics(logs, [])
        self.assertEqual('unmeasured', result['phase_cpu_samples'][0]['status'])
        sample = result['phase_cpu_samples'][1]
        self.assertEqual(3.75, sample['cpu_s'])
        self.assertAlmostEqual(15.008, sample['observed_age_min_s'])
        self.assertAlmostEqual(15.019, sample['observed_age_max_s'])
        self.assertEqual('unmeasured', result['acceptance'])
        self.assertNotIn('cpu15_target', result)
        for invalid in ('ticks_per_second=0', 'ticks_per_second=-1'):
            bad = startup_diagnostics(logs.replace('ticks_per_second=100', invalid), [])
            self.assertEqual('unmeasured', bad['phase_cpu_samples'][1]['status'])

    def test_full_1712ms_frame_and_actual_vsync_are_preserved(self):
        text = ('Flags,IntendedVsync,Vsync,PerformTraversalsStart,DrawStart,FrameCompleted,\n'
                '1,1000000000,1100000000,1150000000,2500000000,2712000000,\n'
                '0,3000000000,3000000000,3001000000,3002000000,3016000000,')
        result = frame_summary(text + '\n' + text)
        self.assertEqual(1712, result['max_ms'])
        self.assertEqual(1712, result['first_draw_max_ms'])
        self.assertEqual(1100000000, result['slowest_frame']['Vsync'])
        self.assertEqual(1150000000, result['slowest_frame']['PerformTraversalsStart'])
        self.assertEqual(1, result['slowest_frame']['Flags'])
        self.assertEqual(result['slowest_frame'], result['slowest_first_draw_frame'])
        self.assertEqual(2, result['count'])

    def test_raw_trace_phase_counters_and_dexopt_never_grant_acceptance(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'capture.json').write_text(json.dumps({'atrace': {'status': 'captured'}, 'dexopt': {'status': 'captured'}}))
            (root / 'perf.log').write_text('startup_cpu_phase process_ms=15000 phase=15s status=unmeasured')
            (root / 'gfxinfo.txt').write_text('')
            result = report(root)
            self.assertEqual('unmeasured', result['cpu15_target']['status'])
            self.assertEqual('unmeasured', result['hub_target'])
            self.assertEqual('unmeasured', result['marker_check']['status'])

    def test_suspend_span_edges_and_repeated_empty_result_subscriptions_are_retained(self):
        logs = ('startup_room_recovery process_ms=500 tid=40 span=1 edge=start\n'
                'startup_room_recovery process_ms=510 tid=41 span=1 edge=end ms=10 status=complete\n'
                'startup_hub_recent_result process_ms=520 tid=42 edge=subscribe\n'
                'startup_hub_recent_result process_ms=530 tid=42 ms=10\n'
                'startup_hub_recent_result process_ms=600 tid=43 edge=subscribe\n'
                'startup_hub_recent_result process_ms=610 tid=43 ms=10\n')
        timeline = startup_diagnostics(logs, [])['timeline']
        self.assertEqual(6, len(timeline))
        self.assertEqual(timeline[0]['span'], timeline[1]['span'])
        self.assertNotEqual(timeline[0]['tid'], timeline[1]['tid'])


if __name__ == '__main__':
    unittest.main()
