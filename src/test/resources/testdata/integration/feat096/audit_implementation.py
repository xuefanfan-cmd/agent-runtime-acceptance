"""Offline 138-row source audit. Does not call a service or execute an acceptance case."""
import argparse
import ast
from collections import Counter
import hashlib
import importlib
import json
from pathlib import Path
import re
from case_dispatch import registry
from case_requirements import REQUIREMENTS, ENVIRONMENT
from acceptance_policy import CONTRACT_BLOCKS
from sync_case_methods import ROOT, JAVA, rows, method_name


def audit():
    design=list(rows())
    sources=list(JAVA.parent.glob('Feat096*Test.java'))
    methods={}
    errors=[]
    for source in sources:
        text=source.read_text(encoding='utf-8-sig')
        pattern=r'@Test\s+@DisplayName\("([^"]+)"\)\s+@Tag\("([^"]+)"\)\s+@Story\("([^"]+)"\)\s+void\s+(\w+)\s*\([^)]*\)\s*throws\s+Exception\s*\{([^}]+)\}'
        for display,tag,story,method,body in re.findall(pattern,text):
            if method in methods:errors.append('Duplicate method: '+method)
            methods[method]={'display':display,'tag':tag,'story':story,'body':body,'class':source.stem}
        if '@Disabled' in text:errors.append('Disabled cases in '+source.name)
    for key in ('display','tag','story'):
        values=[x[key].split(':',1)[0] if key=='story' else x[key] for x in methods.values()]
        errors.extend('Duplicate '+key+': '+x for x,n in Counter(values).items() if n!=1)
    handlers=registry()
    legacy=set()
    probe=(Path(__file__).parent/'probe.py').read_text()
    tree=ast.parse(probe)
    # Explicit branch literals plus the existing module registries.
    for node in ast.walk(tree):
        if isinstance(node,ast.Compare) and isinstance(node.left,ast.Name) and node.left.id=='case':
            for comparison in node.comparators:
                for sub in ast.walk(comparison):
                    if isinstance(sub,ast.Constant) and isinstance(sub.value,str):legacy.add(sub.value)
    for module in ('approvals','missing_identity','faults','states','journey'):
        legacy.update(importlib.import_module(module).CASES)
    legacy.update(('inputEmpty','inputDuplicate','inputIllegal','inputDeploymentLimit','inputHardLimit','wireToken'))
    result=[]
    for row in design:
        identifier,title=row[:2]
        method=method_name(identifier)
        actual=methods.get(method)
        if not actual:
            errors.append('Missing method: '+identifier)
            continue
        if not actual['story'].startswith(identifier+':'):errors.append('Story mismatch: '+method)
        standalone=actual['class']=='Feat096StartupTest'
        if not standalone and method not in handlers and method not in legacy:
            errors.append('Missing probe dispatch: '+method)
        dependencies=sorted(REQUIREMENTS.get(method,()))
        result.append({'id':identifier,'method':method,'selector':actual['class']+'#'+method,
            'sourceBodyPresent':True,'automationState':'known-gap' if dependencies else 'implemented-unverified',
            'dependencies':dependencies,'environment':ENVIRONMENT.get(method,[]),
            'contractGate':CONTRACT_BLOCKS.get(method),
            'runtimeResult':'NOT_RUN_THIS_TURN'})
    if len(result)!=138 or len(methods)!=138:errors.append('Expected exactly 138 design rows and test methods')
    if set(REQUIREMENTS)-set(methods):errors.append('Unknown requirement methods: '+str(set(REQUIREMENTS)-set(methods)))
    files=[*sources,*Path(__file__).parent.glob('*.py')]
    for file in Path(__file__).parent.glob('*.py'):ast.parse(file.read_text(encoding='utf-8-sig'),filename=str(file))
    return {'scope':'SOURCE_AND_DEPENDENCY_AUDIT_NOT_EXECUTION','designRows':len(design),
        'javaMethods':len(methods),'counts':dict(Counter(r['automationState'] for r in result)),
        'errors':errors,'cases':result,'files':[{'path':str(p.relative_to(ROOT)).replace('\\','/'),
        'sha256':hashlib.sha256(p.read_bytes()).hexdigest()} for p in files]}


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args()
    result=audit()
    args.output.parent.mkdir(parents=True,exist_ok=True)
    args.output.write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({k:result[k] for k in ('designRows','javaMethods','counts','errors')},ensure_ascii=False))
    raise SystemExit(1 if result['errors'] else 0)
