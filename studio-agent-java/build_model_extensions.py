#!/usr/bin/env python3
"""Build pinned official model extensions in a fresh isolated directory. Starts no services."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess

ROOT=Path(__file__).resolve().parents[1]
MODULES=[('anthropic','com.anthropic','anthropic-java','2.52.0','0009-anthropic-client-injection.patch'),('openai-official','com.openai','openai-java','4.52.0','0010-responses-client-injection.patch')]
def digest(path):return hashlib.sha256(path.read_bytes()).hexdigest()
def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--upstream',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--maven',type=Path,default=ROOT/'.local/toolchains/mcp-java/apache-maven-3.9.11/bin/mvn')
    parser.add_argument('--repository',type=Path,default=ROOT/'.local/toolchains/mcp-java/repository')
    parser.add_argument('--settings',type=Path,default=ROOT/'.local/toolchains/mcp-java/settings.xml')
    args=parser.parse_args();upstream=args.upstream.resolve();output=args.output.resolve()
    lock=json.loads((ROOT/'studio-agent-java/components.lock.json').read_text())
    commit=subprocess.check_output(['git','-C',str(upstream),'rev-parse','HEAD'],text=True).strip()
    if commit!=lock['commit']:raise SystemExit('Official source commit does not match components.lock.json')
    try:output.relative_to(ROOT)
    except ValueError:raise SystemExit("Build output must be a fresh directory inside the repository")
    output.mkdir(parents=True,exist_ok=False);tree=output/'upstream';tree.mkdir()
    records=[]
    for suffix,group,artifact,version,patch_name in MODULES:
        relative=Path('agentscope-extensions/agentscope-extensions-model')/('agentscope-extensions-model-'+suffix)
        source=upstream/relative;destination=tree/relative
        # Copy the official source; reject pre-edited model extensions before applying our patch.
        for file in (source/'src/main').rglob('*'):
            if file.is_file():
                original=subprocess.check_output(['git','-C',str(upstream),'show','HEAD:'+str(file.relative_to(upstream))])
                if file.read_bytes()!=original:raise SystemExit('Official model source has unrecorded modifications')
        shutil.copytree(source/'src/main',destination/'src/main')
        patch=ROOT/'studio-agent-java/patches'/patch_name
        recorded=next((p['sha256'] for p in lock['patches'] if Path(p['file']).name==patch_name),None)
        if recorded!=digest(patch):raise SystemExit('Model extension patch digest is not locked')
        # --directory is relative to the repository; it cannot touch the original upstream tree.
        prefix=tree.relative_to(ROOT)
        for flags in [['--check'],[]]:subprocess.run(['git','apply',*flags,'--directory='+str(prefix),str(patch)],cwd=ROOT,check=True)
        pom=f'''<project xmlns="http://maven.apache.org/POM/4.0.0"><modelVersion>4.0.0</modelVersion><groupId>io.agentscope</groupId><artifactId>agentscope-extensions-model-{suffix}</artifactId><version>2.0.4-studio.2</version><properties><maven.compiler.release>17</maven.compiler.release><project.build.sourceEncoding>UTF-8</project.build.sourceEncoding><project.build.outputTimestamp>2026-11-01T00:00:00Z</project.build.outputTimestamp></properties><dependencies><dependency><groupId>io.agentscope</groupId><artifactId>agentscope-core</artifactId><version>2.0.4</version></dependency><dependency><groupId>{group}</groupId><artifactId>{artifact}</artifactId><version>{version}</version></dependency></dependencies><build><plugins><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-compiler-plugin</artifactId><version>3.14.1</version></plugin><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-resources-plugin</artifactId><version>3.3.1</version></plugin><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-surefire-plugin</artifactId><version>3.5.4</version></plugin><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-jar-plugin</artifactId><version>3.4.2</version></plugin><plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-install-plugin</artifactId><version>3.1.4</version></plugin></plugins></build></project>'''
        (destination/'pom.xml').write_text(pom)
        command=[str(args.maven.resolve()),'-o','-s',str(args.settings.resolve()),'-Dmaven.repo.local='+str(args.repository.resolve()),'-f',str(destination/'pom.xml'),'-DskipTests','install']
        logfile=output/(suffix+'.log')
        with logfile.open('w') as log:result=subprocess.run(command,cwd=ROOT,stdout=log,stderr=subprocess.STDOUT)
        record={'module':suffix,'sdk':group+':'+artifact+':'+version,'command':command,'exitCode':result.returncode,'patchSha256':digest(patch),'log':str(logfile.relative_to(ROOT))};records.append(record)
        if result.returncode==0:
            jar=destination/'target'/f'agentscope-extensions-model-{suffix}-2.0.4-studio.2.jar';record.update(jar=str(jar.relative_to(ROOT)),jarSha256=digest(jar))
        (output/'manifest.json').write_text(json.dumps({'upstreamCommit':commit,'modules':records,'scope':'build only; not runtime acceptance'},indent=2)+'\n')
        if result.returncode:raise SystemExit(result.returncode)
if __name__=='__main__':main()
