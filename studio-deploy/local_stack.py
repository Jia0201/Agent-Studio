#!/usr/bin/env python3
"""Start the isolated local Java/official-Service slice. Never migrates old databases."""
import argparse
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import urllib.parse
import urllib.request
import time
import shutil
import hashlib
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / '.local/v2-runtime'
UPSTREAM = ROOT / '.local/upstream/agentscope-java-v2.0.4'

def private_json(path, value):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w') as stream:
        json.dump(value, stream)

def pinned_artifact(source):
    """A running JVM must never read a JAR overwritten by a later Maven build."""
    source=Path(source)
    if not source.is_file():raise SystemExit('Build artifact missing: '+str(source))
    with source.open('rb') as stream:digest=hashlib.file_digest(stream,'sha256').hexdigest()
    directory=STATE/'launch-artifacts';directory.mkdir(mode=0o700,exist_ok=True)
    destination=directory/(digest+'-'+source.name)
    if not destination.exists():
        handle,temporary=tempfile.mkstemp(dir=directory,suffix='.tmp');os.close(handle)
        try:
            shutil.copyfile(source,temporary)
            with open(temporary,'rb') as stream:
                if hashlib.file_digest(stream,'sha256').hexdigest()!=digest:raise RuntimeError('Build changed during startup; rebuild before starting')
            os.replace(temporary,destination)
        finally:
            if os.path.exists(temporary):os.unlink(temporary)
    with destination.open('rb') as stream:
        if hashlib.file_digest(stream,'sha256').hexdigest()!=digest:raise RuntimeError('Pinned launch artifact is corrupt')
    return str(destination)

def model_extensions(plugin, *, enable_candidate_extensions=False):
    """Read only the candidate plugin's declared, basename-only extension bundle."""
    plugin=Path(plugin)
    with zipfile.ZipFile(plugin) as archive:
        if enable_candidate_extensions and 'studio-model-capabilities.json' in archive.namelist():
            with archive.open('studio-model-capabilities.json') as resource:raw=resource.read(16385)
            if len(raw)>16384:raise SystemExit('Model extension descriptor is too large')
            descriptor=json.loads(raw)
            names=descriptor.get('extensionArtifacts')
            if descriptor.get('schemaVersion')!=1 or not isinstance(names,list) or not 1<=len(names)<=32:
                raise SystemExit('Invalid model extension descriptor')
            if any(not isinstance(name,str) or Path(name).name!=name or '/' in name or '\\' in name or not name.endswith('.jar') or ',' in name for name in names) or len(names)!=len(set(names)):
                raise SystemExit('Invalid model extension artifact name')
        else:names=['agentscope-extensions-model-openai-2.0.4.jar']
    result=[plugin.parent/'extensions'/name for name in names]
    if any(not path.is_file() or path.is_symlink() for path in result):raise SystemExit('Declared model extension bundle is incomplete')
    return result

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['start', 'stop', 'status'])
    parser.add_argument('--initialize-official-schema',action='store_true',help='Explicitly allow official DP schema initialization in the isolated test database; ordinary restarts only validate')
    parser.add_argument('--enable-candidate-model-extensions', action='store_true',
                        help='Explicitly authorize loading the plugin-declared candidate model bundle; default loads only the existing OpenAI extension')
    parser.add_argument('--components', default='platform,fixtures,mcp,control,data,scheduler,gateway', help='Comma-separated local components; never matches old studio processes')
    args = parser.parse_args()
    selected=set(args.components.split(','))
    if not selected or selected-{'platform','fixtures','mcp','control','data','scheduler','gateway','web','mobile'}:raise SystemExit('Unknown component')
    pidfile = STATE / 'processes.json'
    if args.action in ('stop', 'status'):
        processes = json.loads(pidfile.read_text()) if pidfile.exists() else []
        for item in processes:
            if item['name'] not in selected:continue
            command = subprocess.run(['ps', '-p', str(item['pid']), '-o', 'command='], capture_output=True, text=True).stdout
            alive = item['marker'] in command
            if args.action == 'stop' and alive:
                os.kill(item['pid'], 15)
            print(f"{item['name']}: {'stop requested' if alive and args.action == 'stop' else 'running' if alive else 'stopped'} port={item['port']}")
        return
    if pidfile.exists():
        for item in json.loads(pidfile.read_text()):
            if item['name'] not in selected:continue
            command = subprocess.run(['ps', '-p', str(item['pid']), '-o', 'command='], capture_output=True, text=True).stdout
            if item['marker'] in command:
                raise SystemExit('Existing managed stack is running; inspect status instead of duplicating processes')
    db = json.loads((STATE / 'connections.json').read_text())
    secretfile = STATE / 'service-identity.json'
    if not secretfile.exists():
        private_json(secretfile, {name: secrets.token_urlsafe(48) for name in ('jwt', 'internal', 'vault', 'bootstrapPassword', 'platformToken')})
    identity = json.loads(secretfile.read_text())
    if 'mcpAdminToken' not in identity:
        identity.update({key: secrets.token_urlsafe(48) for key in ('mcpAdminToken','mcpConsumerToken')})
        temporary=secretfile.with_suffix('.new')
        private_json(temporary,identity);temporary.replace(secretfile)
    if 'mcpPlatformToken' not in identity or 'modelResourceToken' not in identity:
        for key in ('mcpPlatformToken','modelResourceToken'):
            if key not in identity:identity[key]=secrets.token_urlsafe(48)
        temporary=secretfile.with_suffix('.new')
        private_json(temporary,identity);temporary.replace(secretfile)
    principals = STATE / 'principals.json'
    if not principals.exists():
        private_json(principals, [{'token': identity['platformToken'], 'tenantId': 'controlled-test', 'workspaceId': 'controlled-test', 'userId': 'controlled-test'}])
    java_home = os.environ.get('JAVA_HOME', '/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home')
    java = str(Path(java_home) / 'bin/java')
    pg = urllib.parse.urlsplit(db['postgresUrl'].removeprefix('jdbc:'))
    if pg.path != '/agent_studio_v2_test' or '/agent_studio_v2_test?' not in db['mysqlUrl']:
        raise SystemExit('Refusing non-test database configuration')
    dsn = f"postgres://{urllib.parse.quote(db['postgresUser'], safe='')}:{urllib.parse.quote(db['postgresPassword'], safe='')}@{pg.netloc}{pg.path}?sslmode=prefer&connect_timeout=5"
    base = {k: v for k, v in os.environ.items() if k.lower() not in ('http_proxy', 'https_proxy', 'all_proxy')}
    base.update({
        'JAVA_HOME': java_home, 'SERVER_ADDRESS': '127.0.0.1', 'SPRING_PROFILES_ACTIVE': 'jdbc',
        'BUILDER_JWT_SECRET': identity['jwt'], 'BUILDER_INTERNAL_TOKEN': identity['internal'], 'BUILDER_VAULT_MASTER_KEY': identity['vault'],
        'BUILDER_CONTROL_URL': 'http://127.0.0.1:18101', 'BUILDER_DATA_URL': 'http://127.0.0.1:18102', 'BUILDER_SCHEDULER_URL': 'http://127.0.0.1:18103',
        'BUILDER_DB_URL': db['postgresUrl'] + '&currentSchema=dp', 'BUILDER_DB_USER': db['postgresUser'], 'BUILDER_DB_PASSWORD': db['postgresPassword'],
        'BUILDER_JPA_DDL_AUTO': 'update' if args.initialize_official_schema else 'validate', 'BUILDER_WORKSPACE_ROOT': str(STATE / 'workspaces'),
        'SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE': '4', 'SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE': '0',
        'SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT': '5000',
        'AISTIO_ENABLE_KUBERNETES': 'false', 'AISTIO_SEED_USERS': 'false', 'AISTIO_HTTP_BIND': '127.0.0.1:18101',
        'AISTIO_PRODUCT_DSN': dsn, 'AISTIO_STORAGE_DSN': dsn + '&search_path=rt',
        'AISTIO_BOOTSTRAP_ADMIN': 'studio-test-admin', 'AISTIO_BOOTSTRAP_PASSWORD': identity['bootstrapPassword'],
        'AISTIO_WORKSPACE_ROOT': str(STATE / 'workspaces'), 'AISTIO_ARTIFACT_ROOT': str(STATE / 'artifacts'),
        # The controlled slice explicitly disables all built-in Agent tools in every snapshot.
        'BUILDER_ALLOW_LOCAL_ENVIRONMENT': 'true',
        'BUILDER_CHANNEL_POLL_INTERVAL_MS': '30000', 'BUILDER_SCHEDULER_CHANNEL_REFRESH_MS': '0',
        'BUILDER_SCHEDULER_CHANNEL_DELIVERY_POLL_MS': '60000',
        'SPRING_SECURITY_USER_PASSWORD': identity['internal'],
        'STUDIO_MANAGED_WAKE_TIMEOUT': '60s',
        'STUDIO_MYSQL_URL': db['mysqlUrl'], 'STUDIO_MYSQL_USER': db['mysqlUser'], 'STUDIO_MYSQL_PASSWORD': db['mysqlPassword'],
        'STUDIO_PRINCIPALS_FILE': str(principals), 'STUDIO_PLATFORM_PORT': '18100',
        'STUDIO_MODEL_PIN_DIRECTORY': str(STATE/'model-pins'), 'STUDIO_MODEL_ALLOWED_ENDPOINTS': 'http://127.0.0.1:18107/v1',
        'STUDIO_GENERATED_ASSET_DIRECTORY': str(STATE/'generated-assets'),
        'CONTROLLED_MODEL_KEY': 'controlled-test-only',
        'STUDIO_PLATFORM_RESOURCE_URL': 'http://127.0.0.1:18100', 'STUDIO_PLATFORM_RESOURCE_TOKEN': identity['modelResourceToken'],
        'STUDIO_MCP_MANAGEMENT_URL': 'http://127.0.0.1:18105', 'STUDIO_MCP_PLATFORM_TOKEN': identity['mcpPlatformToken'],
        'STUDIO_MOBILE_AUDIENCE_ORIGINS': 'http://127.0.0.1:5181',
        'STUDIO_MOBILE_PUBLIC_BASE_URL': 'http://127.0.0.1:5181',
    })
    (STATE/'model-pins').mkdir(exist_ok=True)
    # Trusted static checker only: uploaded Python is data, never executed.
    ruff = ROOT / '.local/toolchains/skill-checks/bin/ruff'
    if ruff.is_file():base['STUDIO_SKILL_RUFF_PATH']=str(ruff)
    integration=STATE/'official-integration.json'
    if integration.exists():base['STUDIO_OFFICIAL_INTEGRATION_FILE']=str(integration)
    base['STUDIO_LOCAL_IDENTITY_FILE']=str(secretfile)
    account=STATE/'accounts.json'
    if account.exists():
        base['STUDIO_ACCOUNT_CONFIG_FILE']=str(account)
        base['STUDIO_COMPAT_API_URL']='http://127.0.0.1:18100'
    assets=STATE/'assets.json'
    if assets.exists():base['STUDIO_ASSET_CONFIG_FILE']=str(assets)
    mcp_config=STATE/'mcp-config.json'
    if 'mcp' in selected and not mcp_config.exists():
        smoke=STATE/'platform-smoke.json'
        if not smoke.exists():raise SystemExit('Run the platform configuration smoke before enabling the controlled MCP binding')
        scope={'tenantId':'controlled-test','workspaceId':'controlled-test','applicationId':json.loads(smoke.read_text())['agentId']}
        private_json(mcp_config,{'port':18105,'timeoutMs':5000,'storageDirectory':str(STATE/'mcp'),'allowedEndpoints':['http://127.0.0.1:18106/mcp'],'principals':[dict(scope,role='admin',token=identity['mcpAdminToken']),dict(scope,role='consumer',token=identity['mcpConsumerToken'])]})
    base['STUDIO_MCP_CONFIG_FILE']=str(mcp_config)
    if 'mcp' in selected and mcp_config.exists():
        managed=json.loads(mcp_config.read_text())
        managed['platformServiceToken']=identity['mcpPlatformToken']
        # Explicit local fixture approval, independent of upstream tool annotations.
        managed.setdefault('approvedReadOnlyPolicies',{'http://127.0.0.1:18106/mcp':['lookup_order']})
        temporary=mcp_config.with_suffix('.new');private_json(temporary,managed);temporary.replace(mcp_config)
    programs = [('platform', 18100, [java, '-jar', str(ROOT / 'studio-platform-java/target/studio-platform-java-0.1.0.jar')], {})]
    programs.append(('fixtures',18106,[os.sys.executable,str(ROOT/'studio-deploy/controlled_services.py')],{}))
    programs.append(('mcp',18105,[java,'-jar',str(ROOT/'studio-mcp/target/studio-mcp-0.1.0.jar')],{}))
    programs.append(('control', 18101, [str(ROOT / '.local/toolchains/go-1.26.10/aistiod'), '--storage-driver=postgres', '--log-format=json'], {}))
    programs.append(('web',5180,[shutil.which('node') or 'node',str(ROOT/'studio-web/node_modules/vite/bin/vite.js'),'--config',str(ROOT/'studio-web/vite.config.ts')],{}))
    programs.append(('mobile',5181,[shutil.which('node') or 'node',str(ROOT/'studio-mobile/node_modules/vite/bin/vite.js'),'--config',str(ROOT/'studio-mobile/vite.config.ts')],{'VITE_STUDIO_PARENT_ORIGINS':'http://127.0.0.1:5180'}))
    for name, module, port, env_key in [('data', 'dataplane', 18102, 'BUILDER_DATA_PORT'), ('scheduler', 'scheduler', 18103, 'BUILDER_SCHEDULER_PORT'), ('gateway', 'gateway', 18104, 'BUILDER_GATEWAY_PORT')]:
        artifact=str(UPSTREAM / f'agentscope-service/service-{module}/target/service-{module}-2.0.4.jar')
        argv=[java,'-Xmx512m','-jar',artifact]
        if name=='data' and name in selected:
            plugin=ROOT/'studio-agent-java/target/studio-agent-java-0.1.0.jar'
            if not plugin.exists():raise SystemExit('AgentScope integration SPI must be built before startup')
            extensions=model_extensions(plugin, enable_candidate_extensions=args.enable_candidate_model_extensions)
            loader_path=','.join([str(plugin),*[str(path) for path in extensions]])
            argv=[java,'-Xmx512m','-Dloader.path='+loader_path,'-cp',artifact,'org.springframework.boot.loader.launch.PropertiesLauncher']
        programs.append((name, port, argv, {env_key: str(port), **({'BUILDER_JPA_DDL_AUTO': 'validate'} if name == 'scheduler' else {})}))
    programs=[item for item in programs if item[0] in selected]
    pinned=[]
    for name,port,argv,overrides in programs:
        launch=[]
        for argument in argv:
            if argument.startswith('-Dloader.path='):launch.append('-Dloader.path='+','.join(pinned_artifact(p) for p in argument.split('=',1)[1].split(',')))
            elif argument.endswith('.jar'):launch.append(pinned_artifact(argument))
            else:launch.append(argument)
        pinned.append((name,port,launch,overrides))
    programs=pinned
    for name, port, argv, _ in programs:
        marker = argv[0] if name == 'control' else argv[-2] if name=='data' else argv[-1]
        if not Path(marker).is_file(): raise SystemExit(f'{name}: build artifact missing')
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(('127.0.0.1', port))
    processes = [item for item in json.loads(pidfile.read_text()) if item['name'] not in selected] if pidfile.exists() else []
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        for name, port, argv, overrides in programs:
            logfile = STATE / f'{name}.log'
            with os.fdopen(os.open(logfile, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600), 'ab') as log:
                process = subprocess.Popen(argv, env=base | overrides, cwd=ROOT, stdin=subprocess.DEVNULL, stdout=log, stderr=log, start_new_session=True)
            processes.append({'name': name, 'pid': process.pid, 'port': port, 'marker': argv[0] if name == 'control' else argv[-2] if name=='data' else argv[-1]})
            print(f'{name}: process started pid={process.pid} port={port}; readiness not yet verified')
            # Official DP and scheduler share dp entities: never race schema creation.
            # Wait for each component's actual health before starting the next.
            health_path = '/' if name in ('web','mobile') else '/healthz' if name in ('platform','control','mcp','fixtures') else '/actuator/health'
            deadline = time.monotonic() + 180
            while time.monotonic() < deadline:
                if process.poll() is not None: raise RuntimeError(f'{name} exited; inspect redacted logs')
                try:
                    with opener.open(f'http://127.0.0.1:{port}{health_path}', timeout=3) as response:
                        if response.status == 200: break
                except (OSError, urllib.error.URLError): pass
                time.sleep(1)
            else: raise RuntimeError(f'{name} health timeout; inspect redacted logs')
            print(f'{name}: health HTTP 200; business validation still pending')
    finally:
        if pidfile.exists(): pidfile.unlink()
        private_json(pidfile, processes)

if __name__ == '__main__':
    main()
