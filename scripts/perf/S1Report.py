"""Offline startup attribution diagnostics. These never grant performance acceptance."""
import re


EVENTS = {
    'startup_application_ready', 'startup_repository_ready', 'startup_sources_ready',
    'startup_hub_recent_ready', 'startup_hub_resume_ready', 'startup_hub_counts_ready',
    'startup_hub_compose_ready', 'startup_image_loader_ready',
    'startup_coordinator_load', 'startup_room_build', 'startup_repository_construct',
    'startup_spool_cleanup', 'startup_room_open', 'startup_room_recovery', 'startup_source_snapshot',
    'startup_hub_recent_result', 'startup_hub_resume_result', 'startup_hub_counts_result',
    'startup_hub_history_visibility_ready', 'startup_hub_resume_query_ready', 'startup_hub_recent_query_ready',
    'startup_focus_effect', 'startup_focus_request', 'startup_focus_event', 'startup_window_focus',
    'startup_cpu_phase', 'startup_artwork_summary',
}
FIXED_VALUES = {'start', 'end', 'subscribe', 'complete', 'failed', 'true', 'false',
                'measured', 'unmeasured', 'counter_unavailable', 'shell', 'shelves', 'local', 'full', '15s'}


def startup_diagnostics(text, draws):
    timeline = []
    for line in text.splitlines():
        match = re.search(r'\b(startup_[a-z_]+) (.*)', line)
        if not match or match[1] not in EVENTS:
            continue
        fields = {'event': match[1]}
        for key, value in re.findall(r'\b([a-z_]+)=([^\s]+)', match[2]):
            if re.fullmatch(r'-?\d+', value):
                fields[key] = int(value)
            elif value in FIXED_VALUES:
                fields[key] = value
        if 'process_ms' in fields:
            timeline.append(fields)
    # Log writes from concurrent threads can arrive out of timestamp order.
    timeline.sort(key=lambda event: (event['process_ms'], event.get('mono_ns', 0)))
    first = {}
    for event in draws:
        first.setdefault(event['event'], event['process_ms'])
    stages = ['startup_hub_shell_first_draw', 'startup_hub_shelves_draw',
              'startup_hub_local_draw', 'startup_hub_full_draw']
    gaps = []
    for before, after in zip(stages, stages[1:]):
        if before in first and after in first:
            gaps.append({'from': before, 'to': after, 'wall_ms': first[after] - first[before]})
    samples = []
    for event in timeline:
        if event['event'] != 'startup_cpu_phase':
            continue
        sample = dict(event)
        required = ('user_ticks', 'system_ticks', 'birth_ticks', 'ticks_per_second',
                    'read_begin_elapsed_ms', 'read_end_elapsed_ms')
        if (sample.get('status') == 'measured' and all(key in sample for key in required)
                and sample['ticks_per_second'] > 0
                and min(sample[key] for key in required) >= 0
                and sample['read_end_elapsed_ms'] >= sample['read_begin_elapsed_ms']
                and sample['read_end_elapsed_ms'] / 1000 >= sample['birth_ticks'] / sample['ticks_per_second']):
            hz = sample['ticks_per_second']
            sample.update(cpu_s=(sample['user_ticks'] + sample['system_ticks']) / hz,
                          cpu_tick_s=1 / hz,
                          observed_age_min_s=sample['read_begin_elapsed_ms'] / 1000 - (sample['birth_ticks'] + 1) / hz,
                          observed_age_max_s=sample['read_end_elapsed_ms'] / 1000 - sample['birth_ticks'] / hz)
        else:
            sample['status'] = 'unmeasured'
        samples.append(sample)
    return {'timeline': timeline, 'draw_stage_gaps': gaps, 'phase_cpu_samples': samples,
            'attribution': {'main_running_runnable': 'unmeasured', 'lazy_measure': 'unmeasured',
                            'class_font_work': 'unmeasured'},
            'acceptance': 'unmeasured'}
