#!/usr/bin/env python3
"""Push-disabled shell on an explicitly named disposable emulator.

Checks that process starts load the retained generation through its verification stamp and fall
back to complete verification when the stamp does not match, that the update process runs only on
demand and exits when idle, and that a payload staged by a scheduled job still leads to the
automatic restart without a resident update connection. Run device-check.py --build first.
"""
import argparse
import importlib.util
from pathlib import Path
import shutil
import sys
import threading
import time

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
sys.dont_write_bytecode = True


def module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    result = importlib.util.module_from_spec(spec)
    sys.modules[name] = result
    spec.loader.exec_module(result)
    return result


fixture = module('complete_device_fixture', ROOT / 'device-check.py')
download = module('complete_download_check', ROOT / 'download-check.py')
UPDATES = fixture.SHELL + ':paravoid_updates'
JOB_BASE = 0x50560000


def build():
    """Embedded A and update B of a shell that restarts automatically (a separate shell contract)."""
    accepted = ROOT / 'build/accepted'
    saved = ROOT / 'build/accepted-device-check'
    if accepted.exists():
        shutil.rmtree(saved, ignore_errors=True)
        shutil.copytree(accepted, saved)
    source = ROOT / 'build/outputs/paravoid/paravoidAndroidDebug'
    try:
        for generation, version in [('A', 1), ('B', 3)]:
            args = [REPO / 'gradlew', '-p', ROOT, 'assembleParavoidAndroidDebug', '--offline', '--no-daemon',
                    '--max-workers=2', f'-Pgeneration={generation}', f'-PpayloadVersion={version}',
                    '-Pbootstrap=embedded', '-PrestartBehavior=automatic']
            if generation == 'B':
                args.append('-Pbaseline')
            output = fixture.command(args, cwd=REPO, timeout=600)
            (fixture.ARTIFACTS / f'{generation}-auto-build.log').write_text(output)
            shutil.copyfile(source / 'shell.apk', fixture.ARTIFACTS / f'{generation}-auto.apk')
            shutil.copyfile(source / 'payload.vpk', fixture.ARTIFACTS / f'{generation}-auto.vpk')
            if generation == 'A':
                shutil.copytree(source / 'baseline-candidate', accepted / 'paravoidAndroidDebug', dirs_exist_ok=True)
            print(f'BUILT {generation}-auto', flush=True)
    finally:
        if saved.exists():
            shutil.rmtree(accepted, ignore_errors=True)
            shutil.copytree(saved, accepted)
            shutil.rmtree(saved)


def wait(predicate, label, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(.5)
    raise AssertionError('Timed out: ' + label)


def pid(d, process):
    return d.run('shell', 'pidof', process, check=False).strip()


def logs(d):
    return d.run('logcat', '-d', '-s', 'ParavoidAndroid:I')


def checked_by(d):
    """How the last cold start admitted its generation, and how long it took."""
    lines = [line for line in logs(d).splitlines() if ' checked in ' in line]
    assert lines, 'No payload check logged'
    line = lines[-1]
    milliseconds = int(line.split(' checked in ')[1].split(' ms')[0])
    return ('stamp' if line.endswith('by verification stamp') else 'complete'), milliseconds


def cold_start(d):
    d.stop()
    d.run('logcat', '-c')
    d.launch(observeUpdates=False)
    d.healthy(d.state()['active']['version'])
    return checked_by(d)


def generation_path(d, name):
    return 'no_backup/paravoid-v1/generations/' + d.state()['active']['directory'] + '/' + name


def stamps(d):
    d.stop()
    d.install('A-auto')
    d.launch(observeUpdates=False)
    d.healthy(1)
    directory = d.state()['active']['directory']
    stamp = f'no_backup/paravoid-v1/stamp-{directory}'
    assert d.run('shell', 'run-as', fixture.SHELL, 'ls', stamp).strip().endswith(stamp)
    timings = {'stamp': [], 'complete': []}
    for _ in range(3):
        kind, ms = cold_start(d)
        assert kind == 'stamp', kind
        timings['stamp'].append(ms)
    print('PASS staged generation recorded a stamp; cold starts skip complete verification', flush=True)

    resources = generation_path(d, 'components/resources.apk')
    for _ in range(3):
        d.stop()
        # Status-change time only, content intact: complete verification once, then a new stamp.
        d.run('shell', f'run-as {fixture.SHELL} sh -c "chmod u+w {resources}; chmod u-w {resources}"')
        kind, ms = cold_start(d)
        assert kind == 'complete', kind
        timings['complete'].append(ms)
        assert cold_start(d)[0] == 'stamp'
    print('PASS changed file metadata verifies completely once, then the new stamp is used', flush=True)

    d.stop()
    d.run('shell', 'run-as', fixture.SHELL, 'rm', stamp)
    assert cold_start(d)[0] == 'complete'
    assert cold_start(d)[0] == 'stamp'
    print('PASS a generation without a stamp (older runtime) verifies completely once', flush=True)

    d.stop()
    d.corrupt(resources)
    d.run('logcat', '-c')
    d.launch(observeUpdates=False)
    # Complete verification refuses the changed bytes; the shell repairs them from its identical
    # embedded release into a new generation directory, as before stamps existed.
    d.healthy(1)
    assert d.state()['active']['directory'] != directory and not d.state()['quarantined']
    assert not d.run('shell', 'run-as', fixture.SHELL, 'ls', stamp, check=False).strip().endswith(stamp)
    repaired = 'no_backup/paravoid-v1/stamp-' + d.state()['active']['directory']
    assert d.run('shell', 'run-as', fixture.SHELL, 'ls', repaired).strip().endswith(repaired)
    print('PASS changed content fails complete verification, drops the stamp and is repaired from the embedded release', flush=True)
    return timings


def idle_exit(d, label):
    # The app asks the update process once, 30 s after its first resume; nothing else binds it.
    wait(lambda: pid(d, UPDATES), 'update process started ' + label, 90)
    wait(lambda: not pid(d, UPDATES), 'update process exited ' + label, 150)
    assert pid(d, fixture.SHELL), 'app process must stay'
    text = logs(d)
    assert 'Update connection released while idle' in text and 'Update process idle; exiting' in text
    print('PASS update process exits when idle with push disabled (' + label + ')', flush=True)


def staged_restart(d, reference):
    d.install('A-auto')
    server = reference.Server(('127.0.0.1', 0), download.catalog(reference, fixture, d, 'B-auto', 3))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    d.run('reverse', 'tcp:18765', 'tcp:' + str(server.server_address[1]))
    thread.start()
    try:
        d.run('logcat', '-c')
        d.launch(observeUpdates=False)
        d.healthy(1)
        # Scheduled check and download jobs stage B; the journal tells the app, which restarts.
        wait(lambda: d.state()['healthy'] is not None and d.state()['healthy']['version'] == 3,
             'automatic restart into staged B', 240)
        assert d.markers()['activity'].startswith('generation=B;')
        print('PASS payload staged by scheduled jobs restarts automatically without a resident connection', flush=True)
    finally:
        server.shutdown()
        thread.join()
        server.server_close()
        d.run('reverse', '--remove', 'tcp:18765')


def on_demand(d):
    # A restarted Activity subscribes to update state (default extras), which keeps the
    # connection while visible; start it as an app that does not, like a launcher.
    d.stop()
    d.run('logcat', '-c')
    d.launch(observeUpdates=False)
    d.healthy(d.state()['active']['version'])
    idle_exit(d, 'app visible, no update UI')
    # A forced periodic job starts the update process on demand; it exits again afterwards.
    d.run('logcat', '-c')
    namespace = ['-n', 'com.lelloman.paravoid.updates'] if int(d.run('shell', 'getprop', 'ro.build.version.sdk')) >= 34 else []
    d.run('shell', 'cmd', 'jobscheduler', 'run', '-f', *namespace, fixture.SHELL, str(JOB_BASE))
    wait(lambda: pid(d, UPDATES), 'update process started by periodic job', 60)
    wait(lambda: not pid(d, UPDATES), 'update process exited after periodic job', 150)
    assert pid(d, fixture.SHELL) and 'Update process idle; exiting' in logs(d)
    print('PASS periodic job starts the update process on demand; it exits when done', flush=True)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--build', action='store_true')
    parser.add_argument('--serial')
    parser.add_argument('--avd')
    parser.add_argument('--no-download', action='store_true',
                        help='Skip the HTTP update (download-check catalog needs a 64-bit ABI list)')
    args = parser.parse_args()
    if args.build:
        build()
    if args.serial or args.avd:
        assert args.serial and args.avd
        device = fixture.Device(args.serial, args.avd)
        reference = module('complete_reference_server', REPO / 'delivery/reference/server.py')
        timings = stamps(device)
        if not args.no_download:
            staged_restart(device, reference)
        on_demand(device)
        print('TIMINGS cold-start payload check ms:', timings, flush=True)
