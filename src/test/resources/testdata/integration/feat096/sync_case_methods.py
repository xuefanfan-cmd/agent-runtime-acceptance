"""Maintainer utility: append missing methods from the established design matrix.

Never changes existing tests, design rows, result history or product code.
Run manually after implementing every corresponding Python dispatch handler.
"""
import re
from pathlib import Path
from case_dispatch import registry

ROOT=Path(__file__).resolve().parents[6]
DESIGN=ROOT/'docs/cases/FEAT-096-event-bus-one-to-many-reactagent.md'
JAVA=ROOT/'src/test/java/com/huawei/ascend/sit/cases/integration/react_travel/Feat096CallBatchDemoTest.java'


def method_name(identifier):
    segments=identifier.removeprefix('FEAT-096.').split('.')
    # The established wire.authToken mapping predates this helper.
    return 'wireToken' if identifier=='FEAT-096.wire.authToken' else segments[0]+''.join(
        s[0].upper()+s[1:] for s in segments[1:])


def rows():
    for line in DESIGN.read_text(encoding='utf-8-sig').splitlines():
        if line.startswith('| FEAT-096.'):
            fields=[x.strip() for x in line.strip('|').split('|')]
            yield fields


if __name__=='__main__':
    existing=JAVA.read_text(encoding='utf-8-sig')
    all_java='\n'.join(p.read_text(encoding='utf-8-sig') for p in JAVA.parent.glob('Feat096*Test.java'))
    methods=set(re.findall(r'void\s+(\w+)\s*\(',all_java))
    implemented=registry()
    addition=[]
    for row in rows():
        identifier,title=row[:2]
        method=method_name(identifier)
        if method in methods:continue
        if method not in implemented:raise ValueError('No actual dispatch body for '+method)
        display=title.replace('"','\\"')
        tag='story-'+identifier.lower().replace('feat-096.','feat-096-').replace('.','-')
        addition.append(f'    @Test @DisplayName("Feat-096 {display}")\n'
                        f'    @Tag("{tag}")\n'
                        f'    @Story("{identifier}: {display}")\n'
                        f'    void {method}() throws Exception {{ probe("{method}", 600); }}\n')
    if addition:
        index=existing.rfind('}')
        JAVA.write_text(existing[:index]+'\n'+'\n'.join(addition)+'\n'+existing[index:],encoding='utf-8')
    print('Appended methods:',len(addition))
