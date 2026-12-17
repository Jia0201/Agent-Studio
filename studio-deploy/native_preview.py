"""Provision a non-administrator for the local AgentScope test stack. Never print credentials."""
import argparse
import contextlib
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request

from preview_environment import database_settings, validate_databases, sandbox_settings
from preview_runtime import NATIVE_GATEWAY, native_integration
from run_backend import session_mode

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / '.local/v2-runtime'
ACCOUNT = 'preview-native-account.json'
LEASE = 'preview-native-lease.json'
ENABLED = 'preview-native.enabled'
INTEGRATION = 'preview-native-integration.json'
SCOPE = re.compile(r'studio-[a-f0-9]{48}')
CONTROLLED = 'studio-' + hashlib.sha256(b'controlled-test/controlled-test/controlled-test').hexdigest()[:48]


class SetupError(Exception):
    pass


def private_json(path):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as stream:
        info = os.fstat(stream.fileno())
        if (info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o600
                or info.st_nlink != 1 or not stat.S_ISREG(info.st_mode) or info.st_size > 65536):
            raise SetupError('Invalid private preview file permissions')
        return json.load(stream)


def write_private(path, doc):
    with tempfile.NamedTemporaryFile('w', dir=path.parent, delete=False) as stream:
        tmp = Path(stream.name)
        try:
            os.fchmod(stream.fileno(), 0o600)
            json.dump(doc, stream)
            stream.flush()
            os.fsync(stream.fileno())
            os.replace(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)


def active_identity(state, identity):
    enabled = state / ENABLED
    if not enabled.exists() and not enabled.is_symlink():
        return identity
    if private_json(enabled) != {'active': True}:
        raise SetupError('Invalid preview opt-in')
    lease = private_json(state / LEASE)
    if set(lease) != {'runtimeAgentScopeToken', 'nativeResourceToken'} or lease.keys() & identity.keys():
        raise SetupError('Conflicting or incomplete native identity')
    return identity | lease


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def call(method, path, token=None, payload=None, allowed=()):
    headers = {'Content-Type': 'application/json'}
    if token:
        headers['Authorization'] = 'Bearer ' + token
    req = urllib.request.Request(NATIVE_GATEWAY + path,
                                 data=json.dumps(payload).encode() if payload is not None else None,
                                 headers=headers, method=method)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    try:
        with opener.open(req, timeout=40) as response:
            return json.load(response) if response.status != 204 else {}
    except urllib.error.HTTPError as error:
        if error.code in allowed:
            return None
        raise SetupError(f'AgentScope {method} {path.split("?")[0][:18]} HTTP {error.code}') from None
    except (ValueError, OSError):
        raise SetupError(f'AgentScope {method} response unavailable. Inspect state before retrying.') from None


def login(account, admin=False):
    reply = call('POST', '/api/auth/login', payload=account)
    me = call('GET', '/api/auth/me', reply['token'])
    if not me.get('userId') or me['userId'] != reply['userId'] or me['username'] != account['username'] \
            or me['isAdmin'] is not admin or (not admin and me['roles'] != ['user']):
        raise SetupError('Unexpected official identity')
    return reply


@contextlib.contextmanager
def provisioner(identity):
    admin = login({'username': 'studio-test-admin', 'password': identity['bootstrapPassword']}, admin=True)
    try:
        yield admin
    finally:
        sessions = call('GET', '/api/user/login-sessions', admin['token'])['items']
        current = [row['id'] for row in sessions if row.get('current') is True]
        if len(current) != 1 or not re.fullmatch('[a-zA-Z0-9_-]+', current[0]):
            raise SetupError('Cannot identify the provisioning session for sign-out')
        call('DELETE', '/api/user/login-sessions/' + current[0], admin['token'])


def grant(admin, uid, namespace):
    if not SCOPE.fullmatch(namespace):
        raise SetupError('Invalid Agent Studio namespace')
    path = '/api/v1/namespaces/' + namespace
    token = admin['token']
    result = call('GET', path, token, allowed=(404,))
    if result is None:
        result = call('POST', '/api/v1/namespaces', token,
                      {'name': namespace, 'displayName': 'Agent Studio', 'members': {uid: ['developer']}})
    ns = result['namespace']
    if (ns['name'] != namespace or ns['tenant'] != 'default' or ns['kind'] != 'shared'
            or ns['archived'] or ns['owner'] != admin['userId'] or ns['displayName'] != 'Agent Studio'):
        raise SetupError('Refusing an unrecognized or archived namespace')
    members = ns.get('members') or {}
    if uid not in members:
        saved = call('PUT', path, token, {'version': ns['version'], 'members': members | {uid: ['developer']}})
        members = saved['namespace']['members']
    if members.get(uid) != ['developer']:
        raise SetupError('Unexpected namespace privileges')


def scopes(db):
    db = database_settings(db, os.environ, {'platform'})
    java = Path(os.environ.get('JAVA_HOME', '/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home')) / 'bin/java'
    driver = Path.home() / '.m2/repository/com/mysql/mysql-connector-j/9.3.0/mysql-connector-j-9.3.0.jar'
    if not java.is_file() or not driver.is_file():
        raise SetupError('Build the platform with JDK 23 and MySQL Connector/J 9.3.0 first')
    env = {'STUDIO_MYSQL_' + name.upper(): db['mysql' + name] for name in ('Url', 'User', 'Password')}
    result = subprocess.run([java, '-cp', driver, ROOT / 'studio-deploy/tools/NativePreviewScopes.java'],
                            capture_output=True, timeout=60, env=env, text=True)
    names = set(result.stdout.splitlines())
    if result.returncode or len(names) > 100 or not all(SCOPE.fullmatch(name) for name in names):
        raise SetupError('Test scope discovery failed. No automatic retry.')
    return names | {CONTROLLED}


def account_for_sync(state, admin):
    path = state / ACCOUNT
    if not path.exists():
        credentials = {'username': 'studio-native-' + secrets.token_hex(10), 'password': secrets.token_urlsafe(40)}
        # Keep the pending identity if the official create result is lost. Never repeat the POST.
        write_private(path, credentials)
        call('POST', '/api/admin/users', admin['token'],
             {'username': credentials['username'], 'initialPassword': credentials['password'], 'roles': ['user']})
    return private_json(path)


def provision(action, state):
    if session_mode(sandbox_settings({}, state)) != 'execution':
        raise SetupError('Native preview requires execution isolation')
    db = private_json(state / 'connections.json')
    validate_databases(db)
    names = scopes(db) if action in ('check', 'sync') else {CONTROLLED}
    print('test scope count:', len(names), flush=True)
    if action == 'check':
        return
    identity = private_json(state / 'service-identity.json')
    if {'runtimeAgentScopeToken', 'nativeResourceToken'} & identity.keys():
        raise SetupError('Already using operator-provisioned credentials')
    lease_file = state / LEASE
    lease = private_json(lease_file) if lease_file.exists() else {}
    if action == 'sync':
        with provisioner(identity) as admin:
            account = account_for_sync(state, admin)
            runtime = login(account)
            for name in sorted(names):
                grant(admin, runtime['userId'], name)
    else:
        if not lease:
            raise SetupError('Run sync before renew')
        runtime = login(private_json(state / ACCOUNT))
    for name in names:
        call('GET', '/api/v1/agents?tenant=default&namespace=' + name, runtime['token'])
    next_lease = {'runtimeAgentScopeToken': runtime['token'],
                  'nativeResourceToken': lease['nativeResourceToken'] if lease else secrets.token_urlsafe(48)}
    native_integration(state, identity | next_lease, str(state / INTEGRATION))
    write_private(lease_file, next_lease)
    write_private(state / ENABLED, {'active': True})
    print('Dedicated user verified, scope access confirmed. No admin identity exported.')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('check', 'sync', 'renew'))
    args = parser.parse_args()
    try:
        with contextlib.closing(os.fdopen(os.open(STATE / '.native-preview.lock',
                os.O_CREAT | os.O_WRONLY | os.O_NOFOLLOW, 0o600), 'w')) as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            provision(args.action, STATE)
    except SetupError as error:
        sys.exit(str(error))
    except Exception as error:
        sys.exit(f'Native preview stopped ({type(error).__name__}). Inspect settings before retrying.')
