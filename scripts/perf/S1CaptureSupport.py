"""Opt-in, owner-run diagnostic reads; never install, compile, reset profiles or change app data."""
from contextlib import contextmanager
import re
import subprocess


CATEGORIES = ('gfx', 'view', 'am', 'dalvik', 'sched', 'freq', 'idle')


def optional_shell(prefix, *command, timeout=30):
    try:
        proc = subprocess.run(prefix + ['shell', *command], text=True, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        return None
    # Some Android 9 builds print a permission error with exit status 0.
    if proc.returncode or re.search(r'permission deni(?:ed|al)|not permitted|securityexception|error:|failed|unknown command|unknown tracing category|not supported',
                                   proc.stdout + proc.stderr, re.I):
        return None
    return proc.stdout


def dexopt_package(text, package):
    """Retain only the exact package block, never other installed-package identities."""
    selected = []
    inside = False
    for line in text.splitlines():
        header = re.match(r'^\s*\[([^\]]+)\]\s*$', line)
        if header:
            inside = header[1] == package
        elif inside and line.strip() and not line.startswith((' ', '\t')):
            inside = False
        if inside:
            selected.append(line)
    return '\n'.join(selected).rstrip() + '\n' if selected else None


def capture_dexopt(prefix, output, package):
    text = optional_shell(prefix, 'dumpsys', 'package', 'dexopt')
    filtered = dexopt_package(text, package) if text else None
    if not filtered:
        return {'status': 'unmeasured', 'reason': 'dexopt_unavailable_or_package_absent'}
    (output / 'dexopt.txt').write_text(filtered)
    return {'status': 'captured', 'file': 'dexopt.txt', 'acceptance': 'unmeasured'}


@contextmanager
def atrace_capture(prefix, output, metadata, enabled):
    """Start before launch, dump before HOME. Stop on failure too; no acceptance inference."""
    state = {'status': 'unmeasured', 'reason': 'not_requested'}
    metadata['atrace'] = state
    started = False
    if enabled:
        result = optional_shell(prefix, 'atrace', '--async_start', '-b', '16384', '-c', *CATEGORIES)
        started = result is not None
        state.update(reason='capture_unavailable')
    try:
        yield
    finally:
        if started:
            trace = optional_shell(prefix, 'atrace', '--async_dump', timeout=45)
            # async_dump leaves tracing running on Android 9. Always restore it to stopped.
            stopped = optional_shell(prefix, 'atrace', '--async_stop', timeout=45)
            if trace and re.search(r'^\s*(?:TRACE:|# tracer:)', trace, re.M):
                (output / 'atrace.txt').write_text(trace)
                state.clear()
                state.update(status='captured', file='atrace.txt', buffer_kib=16384,
                             categories=list(CATEGORIES), overflow='unmeasured',
                             app_sections='unmeasured', thread_attribution='unmeasured',
                             cleanup='stopped' if stopped is not None else 'unmeasured')
            else:
                state.update(reason='trace_dump_unavailable',
                             cleanup='stopped' if stopped is not None else 'unmeasured')
