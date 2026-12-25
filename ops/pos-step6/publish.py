import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
import urllib.request


LAB = Path('ops/pos-step6')
PACKAGE = 'ghcr.io/kkj5158/pos-step6-lab-lenovo-20261225'
REPOSITORY = 'kkj5158/personal-work-os'
BRANCH = 'codex/pos-step6-lab'
WORKFLOW = '.github/workflows/pos-step6-lab.yml'
SERVICES = {
    'web': 'frontend/',
    'api': 'backend/',
    'auth': 'infra/railway-auth/',
    'mcp': 'integrations/orbit-mcp/',
}


def fingerprints():
    state = {service: hashlib.sha256() for service in SERVICES}
    entries = subprocess.check_output(['git', 'ls-tree', '-rz', 'HEAD'])
    for entry in entries.split(b'\0'):
        if not entry:
            continue
        path = os.fsdecode(entry.split(b'\t', 1)[1])
        if path in (str(LAB / 'control.json').replace('\\', '/'), 'ops/pos-step6/README.md'):
            continue
        if path.startswith('docs/') and path.lower().endswith(('.md', '.txt')):
            continue
        selected = [name for name, prefix in SERVICES.items()
                    if path.startswith(prefix) or path == f'ops/pos-step6/profiles/{name}.json']
        for service in selected or SERVICES:
            state[service].update(entry + b'\0')
    return {service: digest.hexdigest() for service, digest in state.items()}


def docker(*args, **kwargs):
    return subprocess.run(['docker', *args], check=True, timeout=180, **kwargs)


def publish(directory, tag, *, built=False):
    image = f'{PACKAGE}:{tag}'
    if not built:
        docker('build', '--platform', 'linux/amd64', '-t', image, str(directory))
    result = docker('push', image, text=True, stdout=subprocess.PIPE)
    digest = re.findall(r'^' + re.escape(tag) + r': digest: (sha256:[a-f0-9]{64}) size:',
                        result.stdout, re.MULTILINE)
    if len(digest) != 1:
        raise RuntimeError(f'Expected a single pushed manifest digest for {tag}')
    return f'{PACKAGE}@{digest[0]}'


def fixture(root, service, fingerprint, suffix):
    profile = json.loads((LAB / 'profiles' / f'{service}.json').read_text())
    if (set(profile) != {'version', 'healthy'} or type(profile['healthy']) is not bool
            or not re.fullmatch(r'[a-z0-9-]{1,24}', profile['version'])):
        raise ValueError(f'Invalid profile for {service}')
    version = f"{profile['version']}.{fingerprint[:12]}"
    mode = 'ready' if profile['healthy'] else 'failure'
    directory = root / service
    directory.mkdir()
    subprocess.run(['go', 'build', '-buildvcs=false', '-trimpath', '-ldflags',
                    f'-s -w -X main.service={service} -X main.version={version} -X main.mode={mode}',
                    '-o', str(directory / 'probe'), str(LAB / 'probe.go')],
                   env={**os.environ, 'CGO_ENABLED': '0', 'GOOS': 'linux', 'GOARCH': 'amd64'},
                   check=True, timeout=90)
    (directory / 'Dockerfile').write_text(
        'FROM scratch\nCOPY --chmod=0555 probe /probe\nUSER 65534:65534\n'
        f'LABEL io.pos.lab.service="{service}" io.pos.lab.fingerprint="{fingerprint}" '
        f'io.pos.lab.version="{version}"\nENTRYPOINT ["/probe"]\nCMD ["serve"]\n')
    tag = f'{service}-{suffix}'
    image = f'{PACKAGE}:{tag}'
    docker('build', '--platform', 'linux/amd64', '-t', image, str(directory))
    check = docker('run', '--rm', '--network', 'none', image, 'version',
                   text=True, stdout=subprocess.PIPE)
    assert check.stdout.strip() == f'{service}:{version}'
    health = subprocess.run(['docker', 'run', '--rm', '--network', 'none', image, 'health'], timeout=20)
    assert health.returncode == (0 if profile['healthy'] else 42), service
    return {'fingerprint': fingerprint, 'version': version, 'image': publish(directory, tag, built=True)}


def main():
    env = os.environ
    if (env['GITHUB_REPOSITORY'] != REPOSITORY or env['GITHUB_REPOSITORY_ID'] != '1330487875'
            or env['GITHUB_EVENT_NAME'] != 'push' or env['GITHUB_REF'] != f'refs/heads/{BRANCH}'
            or env['GITHUB_WORKFLOW_REF'] != f'{REPOSITORY}/{WORKFLOW}@refs/heads/{BRANCH}'
            or subprocess.check_output(['git', 'rev-parse', 'HEAD'], text=True).strip() != env['GITHUB_SHA']):
        raise RuntimeError('Unexpected release source')
    controls = json.loads((LAB / 'control.json').read_text())
    if controls.get('fail') is True:
        raise SystemExit('Intentional STEP 6 CI failure')
    delay = controls.get('delay', 0)
    if type(delay) is not int or not 0 <= delay <= 90:
        raise ValueError('Invalid CI delay')
    time.sleep(delay)
    run_id, attempt = (int(env[name]) for name in ['GITHUB_RUN_ID', 'GITHUB_RUN_ATTEMPT'])
    suffix = f'{run_id}-{attempt}'
    token = env.pop('GHCR_TOKEN')
    with tempfile.TemporaryDirectory(prefix='pos-step6-') as temp:
        os.environ['DOCKER_CONFIG'] = str(Path(temp) / 'docker-config')
        docker('login', 'ghcr.io', '-u', 'kkj5158', '--password-stdin', input=token, text=True,
               stdout=subprocess.DEVNULL)
        root = Path(temp) / 'images'
        root.mkdir()
        services = {service: fixture(root, service, digest, suffix)
                    for service, digest in fingerprints().items()}
        directory = root / 'release'
        directory.mkdir()
        manifest = {'schema': 1, 'repository': REPOSITORY, 'repository_id': 1330487875,
                    'workflow': WORKFLOW, 'event': 'push', 'branch': BRANCH,
                    'head_sha': env['GITHUB_SHA'], 'run_id': run_id, 'run_attempt': attempt,
                    'services': services}
        (directory / 'release.json').write_text(json.dumps(manifest, sort_keys=True) + '\n')
        (directory / 'Dockerfile').write_text('FROM scratch\nCOPY release.json /release.json\n')
        release = publish(directory, f'release-{suffix}')
        shutil.rmtree(os.environ['DOCKER_CONFIG'])
    digest = release.split('@', 1)[1]
    marker = {'state': 'success', 'context': 'pos-step6-lab/release',
              'description': f'{attempt} {digest}',
              'target_url': f'https://github.com/{REPOSITORY}/actions/runs/{run_id}/attempts/{attempt}'}
    request = urllib.request.Request(f'https://api.github.com/repos/{REPOSITORY}/statuses/{env["GITHUB_SHA"]}',
                                     json.dumps(marker).encode(), headers={
                                         'Authorization': f'Bearer {token}', 'User-Agent': 'pos-step6-lab',
                                         'Accept': 'application/vnd.github+json', 'Content-Type': 'application/json',
                                         'X-GitHub-Api-Version': '2022-11-28'})
    with urllib.request.urlopen(request, timeout=12) as response:
        if response.status != 201:
            raise RuntimeError('Failed to record the pushed release digest')
    print(f'POS_STEP6_RELEASE_DIGEST={digest}', flush=True)


if __name__ == '__main__':
    main()
