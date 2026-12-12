"""osv_gate.py with a fake osv-scanner (no network): severity gate per target mode, scanner errors are failures."""
import json
import os
import subprocess
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
GATE = os.path.join(HERE, 'osv_gate.py')


def expect(cond, label, detail=''):
    if not cond:
        print(f'FAIL {label}\n{detail}')
        sys.exit(1)
    print(f'ok   {label}')


def pkg(name, version, score=None):
    vulns = [] if score is False else [{'id': f'GHSA-{name}'}]
    groups = [] if score is False else [{'ids': [f'GHSA-{name}'], 'max_severity': score}]
    return {'package': {'name': name, 'version': version}, 'vulnerabilities': vulns, 'groups': groups}


def run(d, packages, mode, exit_code=None, lock=None):
    """Fake scanner prints {'results': [{'packages': packages}]} and exits like osv-scanner (1 = vulnerabilities)."""
    out = json.dumps({'results': [{'packages': packages}]} if packages else {'results': []})
    code = exit_code if exit_code is not None else (1 if any(p['vulnerabilities'] for p in packages) else 0)
    fake = os.path.join(d, 'osv-scanner')
    with open(fake, 'w') as f:
        f.write(f'#!{sys.executable}\nimport sys\nsys.stdout.write({out!r})\nsys.exit({code})\n')
    os.chmod(fake, 0o755)
    target = os.path.join(d, 'package-lock.json')
    with open(target, 'w') as f:
        json.dump(lock or {}, f)
    env = {k: v for k, v in os.environ.items() if k != 'GITHUB_STEP_SUMMARY'}
    return subprocess.run([sys.executable, '-I', GATE, '--scanner', fake, f't={mode}:{target}'], capture_output=True, text=True, env=env)


def main():
    lock = {'packages': {'': {}, 'node_modules/devonly': {'version': '1.0.0', 'dev': True},
                         'node_modules/shipped': {'version': '2.0.0'}}}
    cases = [
        ('prod: CRITICAL fails', [pkg('a', '1', '9.8')], 'prod', None, 1),
        ('prod: HIGH fails', [pkg('a', '1', '7.0')], 'prod', None, 1),
        ('prod: MODERATE / LOW / no score reported, not failed', [pkg('a', '1', '6.9'), pkg('b', '1', '1.0'), pkg('c', '1', None)], 'prod', None, 0),
        ('prod: clean packages pass', [pkg('a', '1', False)], 'prod', None, 0),
        ('report: CRITICAL listed, never fails', [pkg('a', '1', '9.8')], 'report', None, 0),
        ('npm: HIGH in a dev-only package does not fail', [pkg('devonly', '1.0.0', '8.1')], 'npm', None, 0),
        ('npm: HIGH in a shipped package fails', [pkg('shipped', '2.0.0', '8.1')], 'npm', None, 1),
        ('scanner error (exit 127) is a failure, not a clean scan', [pkg('a', '1', False)], 'prod', 127, 1),
        ('no packages found is a failure', [], 'prod', 128, 1),
        ('no packages with exit 0 is a failure', [], 'prod', 0, 1),
    ]
    with tempfile.TemporaryDirectory() as d:
        for label, packages, mode, code, want in cases:
            r = run(d, packages, mode, code, lock)
            expect(r.returncode == want, label, r.stdout + r.stderr)
        r = run(d, [pkg('a', '1', '6.9')], 'prod', None, lock)
        expect('| t | a 1 | MODERATE | GHSA-a | shipped |' in r.stdout and '| t | 1 | 1 | 0 |' in r.stdout,
               'summary lists package count, finding, severity and gate decision', r.stdout)
    print('all passed')


if __name__ == '__main__':
    main()
