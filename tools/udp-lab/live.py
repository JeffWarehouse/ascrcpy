"""Run one real session through a loopback-only media and ADB relay."""
import argparse
import ipaddress
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent


def stop(proc):
    if proc and proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--host', type=ipaddress.IPv4Address, required=True)
    parser.add_argument('--adb-port', required=True, type=int)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--profile', default='lan')
    parser.add_argument('--quality', default='clear')
    parser.add_argument('--seconds', type=int, default=30)
    parser.add_argument('--clicks', type=int, default=0)
    parser.add_argument('--adb-delay', type=int, default=0)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--out', required=True, type=Path)
    args = parser.parse_args()
    if not args.host.is_private or args.host.is_loopback:
        if args.host not in ipaddress.ip_network('100.64.0.0/10'):
            parser.error('specify the private or tailnet address of the lab gateway')
    args.out.mkdir(parents=True, exist_ok=False)
    phone = args.out / 'client'
    driver = [sys.executable, '-B', ROOT / 'android/driver.py', '--serial', args.serial,
              '--port', '15555', '--quality', args.quality, '--seconds', str(args.seconds), '--out', phone]
    if args.apk:
        driver.extend(['--apk', args.apk])
    client = clicks = None
    with (args.out / 'link.jsonl').open('x') as link, (args.out / 'clicks.jsonl').open('x') as output:
        relay = subprocess.Popen(['node', ROOT / 'proxy.js', str(args.host), args.profile,
                                  str(args.adb_port), str(args.adb_delay)], stdout=link, stderr=subprocess.PIPE)
        try:
            if not relay.stderr.readline().startswith(b'Lab UDP ready'):
                raise SystemExit('Relay startup failed. Check ports, target and profile.')
            client = subprocess.Popen(driver)
            while client.poll() is None:
                if relay.poll() is not None:
                    raise SystemExit('Relay stopped unexpectedly')
                if args.clicks and not clicks and (phone / 'ready.json').is_file():
                    clicks = subprocess.Popen([sys.executable, '-B', ROOT / 'latency/measure.py',
                                               '--serial', args.serial, '--avd', 'AScrcpyLab',
                                               '--count', str(args.clicks)], stdout=output)
                time.sleep(.2)
            if client.returncode:
                return client.returncode
            if args.clicks and (clicks is None or clicks.poll() != 0):
                raise SystemExit('Click test failed or incomplete. Check target page and test duration.')
            return 0
        finally:
            for child in (clicks, client, relay):
                stop(child)


if __name__ == '__main__':
    sys.exit(main())
