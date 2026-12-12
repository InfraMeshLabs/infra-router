"""OSV-Scanner gate for security-scan.yml (SEC-04c, D349).

    python3 osv_gate.py --scanner PATH NAME=MODE:FILE [...]

MODE: prod   - every package ships (Gradle runtimeClasspath SBOM): HIGH / CRITICAL fail the run
      npm    - package-lock.json: HIGH / CRITICAL fail only for packages that are not dev-only
      report - listed, never fail (full Gradle SBOM incl. test / build-time dependencies)
MODERATE / LOW / UNKNOWN (no CVSS score) are reported, never fail. Severity = OSV max_severity (CVSS base score).
A scanner error (exit other than 0 / 1) or a target with no packages fails: it is not a clean result.
Exceptions belong in an osv-scanner.toml next to the scanned file (id + reason + ignoreUntil, with the SEC number).
"""
import argparse
import json
import os
import subprocess
import sys

GATED = ('CRITICAL', 'HIGH')


def level(score):
    try:
        s = float(score)
    except (TypeError, ValueError):
        return 'UNKNOWN'
    return 'CRITICAL' if s >= 9 else 'HIGH' if s >= 7 else 'MODERATE' if s >= 4 else 'LOW'


def scan(scanner, path):
    r = subprocess.run([scanner, 'scan', 'source', '--all-packages', '--format', 'json', '-L', path],
                       capture_output=True, text=True)
    if r.returncode not in (0, 1):
        raise RuntimeError(f'osv-scanner exited {r.returncode} on {path}: {r.stderr.strip()[-300:]}')
    pkgs = [p for res in (json.loads(r.stdout).get('results') or []) for p in res['packages']]
    if not pkgs:
        raise RuntimeError(f'osv-scanner found no packages in {path}')
    return pkgs


def npm_prod(lockfile):
    """(name, version) of every package-lock entry that is not dev-only."""
    lock = json.load(open(lockfile, encoding='utf-8')).get('packages', {})
    return {(k.rsplit('node_modules/', 1)[-1], v.get('version')) for k, v in lock.items() if k and not v.get('dev')}


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument('--scanner', required=True)
    ap.add_argument('targets', nargs='+')
    args = ap.parse_args(argv)
    rows, failed, lines = [], False, ['### OSV-Scanner', '', '| Target | Packages | Vulnerable | Gated |', '|---|---|---|---|']
    for target in args.targets:
        name, _, rest = target.partition('=')
        mode, _, path = rest.partition(':')
        if mode not in ('prod', 'npm', 'report') or not path:
            raise SystemExit(f'bad target {target!r}')
        try:
            pkgs = scan(args.scanner, path)
        except RuntimeError as e:
            print(f'::error::{name}: {e}')
            lines.append(f'| {name} | scanner error | - | FAIL |')
            failed = True
            continue
        prod = npm_prod(path) if mode == 'npm' else None
        vulnerable = gated = 0
        for p in pkgs:
            pkg = p['package']
            if not p.get('vulnerabilities'):
                continue
            vulnerable += 1
            ships = mode == 'prod' or (mode == 'npm' and (pkg['name'], pkg['version']) in prod)
            for g in p.get('groups') or [{'ids': [v['id'] for v in p['vulnerabilities']]}]:
                sev = level(g.get('max_severity'))
                gate = ships and sev in GATED
                gated += gate
                rows.append(f"| {name} | {pkg['name']} {pkg['version']} | {sev} | {', '.join(g['ids'][:3])} | "
                            f"{'FAIL' if gate else ('shipped' if ships else 'not shipped')} |")
        failed |= gated > 0
        lines.append(f'| {name} | {len(pkgs)} | {vulnerable} | {gated} |')
    if rows:
        lines += ['', '| Target | Package | Severity | Advisory | Gate |', '|---|---|---|---|---|'] + rows
    report = '\n'.join(lines) + '\n'
    print(report)
    if os.environ.get('GITHUB_STEP_SUMMARY'):
        with open(os.environ['GITHUB_STEP_SUMMARY'], 'a', encoding='utf-8') as f:
            f.write(report)
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
