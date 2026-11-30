"""Build unchanged resource Demo and test-owned extensions without writing the Solution checkout."""
from pathlib import Path
import argparse,hashlib,json,shutil,subprocess,zipfile,re,os

def digest(p): return hashlib.sha256(p.read_bytes()).hexdigest()
def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--solution',required=True,type=Path)
    parser.add_argument('--repository',required=True,type=Path)
    parser.add_argument('--settings',required=True,type=Path)
    args=parser.parse_args()
    assets=Path(__file__).resolve().parent; repo=assets.parents[5]
    root=repo/'target/feat129-130-host';root.mkdir(parents=True,exist_ok=True)
    original=args.solution/'common/agents/moa-agent-demo'
    records={}
    for role in ['resource','business']:
        stage=root/role;stage.mkdir(exist_ok=True)
        source=original/('moa-agent-resource-demo' if role=='resource' else 'mock')
        copied=source/'src/main' if role=='resource' else assets/'host/business'
        if (stage/'src').exists(): shutil.rmtree(stage/'src')
        shutil.copytree(copied,stage/'src/main')
        pom=(source/'pom.xml').read_text(encoding='utf-8')
        pom=re.sub(r'<relativePath>.*?</relativePath>','<relativePath/>',pom,count=1)
        pom=pom.replace('<version>${revision}</version>','<version>0.1.4</version>',1)
        if role=='business':pom=pom.replace('<artifactId>moa-agent-demo-mock</artifactId>','<artifactId>moa-feat129-130-business-mock</artifactId>')
        (stage/'pom.xml').write_text(pom,encoding='utf-8')
        log=root/(role+'-build.log')
        command=[shutil.which('mvn') or 'mvn','-o','-s',str(args.settings.resolve()),'-f',str(stage/'pom.xml'),'clean','install','-Dmaven.test.skip=true','-Dformatter.skip=true','-Dmaven.repo.local='+str(args.repository.resolve())]
        with log.open('w',encoding='utf-8') as stream:subprocess.run(command,stdout=stream,stderr=subprocess.STDOUT,check=True)
        records[role]={'source':str(copied),'input_sha256':{str(p.relative_to(copied)):digest(p) for p in copied.rglob('*') if p.is_file()},'log':str(log)}
    base=args.repository/'com/moaagent/moa-agent-resource-demo/0.1.4/moa-agent-resource-demo-0.1.4.jar'
    unpack=root/'compile-dependencies'
    if unpack.exists():shutil.rmtree(unpack)
    unpack.mkdir()
    with zipfile.ZipFile(base) as z:
        for name in z.namelist():
            if name.startswith('BOOT-INF/lib/') and name.endswith('.jar'):z.extract(name,unpack)
    libraries=sorted((unpack/'BOOT-INF/lib').glob('*.jar'))
    classes=root/'extension-classes'
    if classes.exists():shutil.rmtree(classes)
    classes.mkdir()
    sources=sorted((assets/'host/extension/java').rglob('*.java'))
    # Compile only against the SUT's dependency graph, never the acceptance JVM graph.
    arguments=['-encoding','UTF-8','--release','21','-parameters','-cp',os.pathsep.join(map(str,libraries)),'-d',str(classes),*map(str,sources)]
    argfile=root/'javac.args';argfile.write_text('\n'.join('"'+str(x).replace('\\','/')+'"' for x in arguments),encoding='utf-8')
    with (root/'extension-build.log').open('w',encoding='utf-8') as log:subprocess.run(['javac','@'+str(argfile)],stdout=log,stderr=subprocess.STDOUT,check=True)
    shutil.copytree(assets/'host/extension/resources',classes,dirs_exist_ok=True)
    ext=root/'moa-acceptance-extension.jar'
    with zipfile.ZipFile(ext,'w',zipfile.ZIP_DEFLATED) as z:
        for p in classes.rglob('*'):
            if p.is_file():z.write(p,p.relative_to(classes).as_posix())
    # Existing frozen pre-feature MOA is reused only as the compatibility control.
    old=args.repository/'com/moaagent/moa-feat129-130-resource-demo/0.1.4/moa-feat129-130-resource-demo-0.1.4-pre129.jar'
    baseline=base.with_name('moa-agent-resource-demo-0.1.4-pre129.jar')
    if old.exists():
        with zipfile.ZipFile(old) as z:
            key=next(n for n in z.namelist() if re.match(r'BOOT-INF/lib/moa-agent-[0-9].*\.jar$',n)); frozen=z.read(key)
        with zipfile.ZipFile(base) as z,zipfile.ZipFile(baseline,'w',zipfile.ZIP_DEFLATED) as out:
            for n in z.namelist():out.writestr(n,frozen if re.match(r'BOOT-INF/lib/moa-agent-[0-9].*\.jar$',n) else z.read(n))
        records['baseline']={'jar':str(baseline),'sha256':digest(baseline),'frozen_moa_sha256':hashlib.sha256(frozen).hexdigest()}
    records['base']={'jar':str(base),'sha256':digest(base)}
    business=args.repository/'com/moaagent/moa-feat129-130-business-mock/0.1.4/moa-feat129-130-business-mock-0.1.4.jar'
    records['business_artifact']={'jar':str(business),'sha256':digest(business)}
    extension_inputs=[p for p in (assets/'host/extension').rglob('*') if p.is_file()]
    records['extension']={'jar':str(ext),'sha256':digest(ext),'inputs':{str(p.relative_to(assets)):digest(p) for p in extension_inputs}}
    records['test_resources']={str(p.relative_to(assets)):digest(p) for p in assets.rglob('*')
            if p.is_file() and '__pycache__' not in p.parts and not p.name.endswith('.local.json')}
    with zipfile.ZipFile(base) as z:
        records['product_libraries']={n:hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if re.match(r'BOOT-INF/lib/(moa-agent|agent-core-java|agent-service-app)-[0-9].*\.jar$',n)}
    (root/'build-manifest.json').write_text(json.dumps(records,ensure_ascii=False,indent=2),encoding='utf-8')
    print('Built original Demo, test business service and external extension:',root)
if __name__=='__main__':main()
