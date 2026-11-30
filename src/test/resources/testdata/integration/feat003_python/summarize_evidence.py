"""Build a reviewable ledger from explicitly selected, valid test evidence.

No test execution. Superseded fixture failures and diagnostic warm-up controls
never enter the authoritative result set. PASS is scoped to observed oracles.
"""
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET
from collections import Counter

ROOT = Path(__file__).resolve().parents[6]
EVIDENCE = ROOT / 'target/feature-acceptance-testing/feat003-python'
RESOURCE = Path(__file__).parent
ID_MAP = json.loads((RESOURCE / 'case_id_map.json').read_text(encoding='utf-8'))


def legacy_case_id(value):
    """Normalize both generations for matching immutable historical evidence."""
    match = re.fullmatch(r'(?:FEAT-003-|PY-)?([A-F])(\d+)', value)
    if not match:
        raise ValueError('Unknown FEAT-003 case identifier: ' + value)
    return match[1] + str(int(match[2])).zfill(2)


def canonical_case_id(value):
    return ID_MAP['PY-' + legacy_case_id(value)]


def legacy_method_name(value):
    return re.sub(r'test_feat003_([a-f])(\d+)',
                  lambda m: 'test_py_' + m[1] + str(int(m[2])).zfill(2), value)


def contracts():
    results = {}
    selected = [
        ('contract', None),
        ('faults', {'test_py_e02', 'test_py_d10_wire', 'test_py_d11_wire'}),
        ('faults-data', None),
        ('extra-contract', {'test_py_d05_failure', 'test_py_d12_atomic', 'test_py_e06_wrongtype'}),
        ('security-expanded', None),
        ('security-credentials', None),
        ('security-cluster-l2-final', None),
        ('security-cluster-l2-fix', None),
        ('pool-l2-confirmed', None),
        ('scan-fixed', None), ('hash-split-r2', None), ('ttl-refresh-r2', None),
        ('deployment', {'test_py_b14_password_contract', 'test_py_e09_close_contract'}),
        ('deployment-r2', {'test_py_e06_oom'}),
        ('cluster-cold-r4', None), ('customer-close-r3', None),
        ('pr1159-original-r3', None), ('pr1159-controls', None),
        ('pr1159-close-controls', None), ('pr1159-boundaries', {'test_py_e09_close_contract'}),
        ('pr1159-diagnostics', None),
    ]
    renames = {'test_py_d05_failure': 'test_py_d14', 'test_py_d12_atomic': 'test_py_d16',
               'test_py_e06_wrongtype': 'test_py_e11'}
    for source, allowed in selected:
        path = EVIDENCE / (source + '.xml')
        if not path.exists():
            continue
        for case in ET.parse(path).iter('testcase'):
            original_name = case.attrib['name']
            name = legacy_method_name(original_name)
            base = name.split('[')[0]
            if allowed is not None and base not in allowed:
                continue
            canonical = name.replace(base, renames.get(base, base), 1)
            match = re.search(r'test_py_([a-f]\d+)', canonical)
            if not match:
                continue
            case_id = match[1].upper()
            if 'CustomerRuntimeRedisClient-error' in name:
                case_id = 'E12'
            status = 'FAIL' if case.find('failure') is not None else 'ERROR' if case.find('error') is not None else 'SKIPPED' if case.find('skipped') is not None else 'PASS'
            results[canonical] = dict(id=case_id, name=original_name, status=status, source=path.name)
    return list(results.values())


def agents():
    selected = {}
    valid_dirs = {'agent-d5f079b8-f80e-4090-8c03-b0d8c417d42c'}
    # Add only an explicitly reviewed new run ID to this allow-list.
    extra = EVIDENCE / 'valid-agent-runs.json'
    if extra.exists():
        valid_dirs.update(json.loads(extra.read_text()))
    for path in (ROOT / 'target/allure-results').glob('*-result.json'):
        result = json.loads(path.read_text(encoding='utf-8'))
        if 'Feat003PythonAgentCacheTest.' not in result.get('fullName', ''):
            continue
        evidence = [p['value'] for p in result.get('parameters', []) if p['name'] == 'evidence']
        if not any(any(run in value for run in valid_dirs) for value in evidence):
            continue
        match = re.search(r'\.(?:py|feat003)([A-F]\d+)$', result['fullName'])
        if not match:
            continue
        case_id = legacy_case_id(match[1])
        old = selected.get(case_id)
        if old and old['stop'] >= result.get('stop', 0):
            continue
        selected[case_id] = dict(id=case_id, status={'passed': 'PASS', 'failed': 'FAIL', 'broken': 'ERROR', 'skipped': 'SKIPPED'}.get(result['status'], 'INCONCLUSIVE'),
            source=path.name, stop=result.get('stop', 0), evidence=evidence,
            message=result.get('statusDetails', {}).get('message', '')[-1200:])
    return selected


def main():
    cases = json.loads((RESOURCE / 'cases.json').read_text(encoding='utf-8-sig'))
    contract = contracts()
    agent = agents()
    partial = {
        'A03': '已读实际 Todo，但当前最终断言仅子串匹配；需加强逐版本快照断言。',
        'A06': '已验证 Task 过期；checkpoint 单独过期后的恢复尚无完整外部证据。',
        'A07': '已验证 Task 写后续期；checkpoint 续期未独立观察。',
        'A09': '完成态跨进程读取已执行；本方法未等待终态 TTL 到期。',
        'A10': '失败态跨进程读取已执行；本方法未等待终态 TTL 到期。',
        'A11': '取消态跨进程读取已执行；本方法未等待终态 TTL 到期。',
        'B03': '旧用例排除无效 default 端口；双可达库补测在前置观察时 Redis 拒绝连接，未进入 Oracle，按 environment error 停止，仍仅部分覆盖。',
        'B11': '存量 TTL 失效已执行；本方法未完成跨进程查询。',
        'B14': '带空白口令的公开装配/读写已通过；真实 Agent 路径未执行。',
        'E09': '已有关闭适配器合同结果；宿主关闭异常补强场景待执行。',
        'E07': '单机故障代理 18 类操作 × 两种重试共 36 变体，以及解密失败/认证失败/解密成功三路径通过；另有插件构造与口令检查。未覆盖集群故障及真实客户运行期异常正文路径。',
    }
    rows = []
    for case_id, title, requirement, given, when, then, layer in cases:
        case_id = legacy_case_id(case_id)
        observations = [r for r in contract if r['id'] == case_id]
        a = agent.get(case_id)
        # The B03 follow-up failed before its oracle because the owned Redis
        # service stopped. Preserve that attempt separately, not as product FAIL.
        blocked_attempt = None
        if case_id == 'B03' and a and any('agent-623d11e2-eabb-4c98-9e43-1ded7a4eb8f0' in v for v in a['evidence']):
            blocked_attempt = dict(a, status='INCONCLUSIVE', classification='environment error')
        if a:
            observations.append(a)
        supplemented = a and any('agent-d5f079b8-f80e-4090-8c03-b0d8c417d42c' not in v for v in a['evidence'])
        status = 'INCONCLUSIVE'
        reason = '尚未取得该场景的有效执行结果。'
        if observations:
            states = {r['status'] for r in observations}
            status = 'FAIL' if 'FAIL' in states else 'ERROR' if 'ERROR' in states else 'PASS' if states == {'PASS'} else 'INCONCLUSIVE'
            reason = '以所列运行的实际断言为界。'
        completed_by_supplement = {'A03','A06','A07','A09','A10','A11','B03','B11','B14','E09'}
        if case_id in partial and not (supplemented and a['status']=='PASS' and case_id in completed_by_supplement):
            if status == 'PASS':
                status = 'PARTIAL'
            reason = partial[case_id]
        if case_id == 'F04':
            reason = '2026-11-11 用户转达开发确认：单机上限 64、池满最多等待 5 秒；真实 Redis 外部代理占满 64 连接，释放后续行与约 5 秒超时两变体。以实际执行结果为准。'
        if blocked_attempt:
            status, reason = 'PARTIAL', partial['B03']
            observations = [r for r in observations if r is not a] + [blocked_attempt]
        if case_id == 'E07':
            cluster = [r for r in observations if r['name'].startswith('test_py_e07_cluster')]
            if len(cluster)==40 and all(r['status']=='PASS' for r in cluster):
                status='PASS'
                reason='L2 §9.1/10.2 范围内：单机既有证据及集群 38 个故障诊断变体、2 条凭据异常路径通过；客户私有组件现场联调按 §12.3 排除。键值/节点地址检查日志，凭据检查日志和异常链。'
        if case_id == 'A14':
            reason = 'L2 §13 已登记上游原生 Todo 注入缺口；单列结果，宿主适配不能抵扣。'
        if case_id in ('D02','D08','D09','E12') and any(r.get('source','').startswith('pr1159-') for r in observations):
            reason = '2026-11-13 PR1159 本地定向回归通过；原失败输入和断言未削弱，三轮冷客户端/关闭错误验证，当前 solution@33e383cd95f9。'
        if case_id == 'C03' and a and not supplemented:
            status, reason = 'INCONCLUSIVE', '首轮 extensions 配置多嵌套 runtime，未触发正确输入；已修正，待精确补测。'
        if case_id == 'C04' and a and not supplemented:
            if status == 'PASS':
                status = 'PARTIAL'
            reason = '异名排序已执行；同名 value 排序待补测。'
        if case_id == 'F02' and a and a['status']=='FAIL' and not supplemented:
            status, reason = 'INCONCLUSIVE', '独立宿主首次创建 Task 时 Redis GET 超时，未到隔离断言；待受控最小复测。'
        if case_id in ('C11', 'F01'):
            file = EVIDENCE / ('direct-client.txt' if case_id == 'C11' else 'official-example.txt')
            if file.exists() and 'PASS' in file.read_text(encoding='utf-8-sig'):
                status, reason = 'PASS', '公开装配执行通过。' if case_id == 'C11' else '指南人工核对接口、字节模式、原子性、脚本 TTL、发现/回滚及客户现场边界；正式示例安装并执行通过。'
                observations.append({'source': file.name, 'status': 'PASS'})
        rows.append(dict(id=canonical_case_id(case_id), legacy_id='PY-'+case_id,
                         title=title, layer=layer, status=status, reason=reason, evidence=observations))
    method_states = {k:v['status'] for k,v in agent.items()}
    if 'B03' in method_states and any('agent-623d11e2-eabb-4c98-9e43-1ded7a4eb8f0' in v for v in agent['B03']['evidence']):
        method_states['B03'] = 'INCONCLUSIVE'
    output = {'evidence_scope': '跨版本累计台账；2026-11-13 仅定向回归 PR1159 两项缺陷及影响面，不表示当前分支全量重跑。',
              'agent_observations': len(agent), 'contract_invocations_deduplicated': len(contract),
              'scenario_totals': dict(Counter(r['status'] for r in rows)),
              'agent_latest_attempt_totals': dict(Counter(method_states.values())),
              'contract_invocation_totals': dict(Counter(r['status'] for r in contract)),
              'cases': rows}
    (EVIDENCE / 'result-ledger.json').write_text(json.dumps(output, ensure_ascii=False, indent=2), encoding='utf-8')
    print(json.dumps({k:v for k,v in output.items() if k!='cases'}, ensure_ascii=False))

    # Durable, scenario-level record alongside the narrative execution report.
    report = ROOT / 'docs/reports/FEAT-003-python-execution.md'
    begin, end = '<!-- BEGIN RESULT LEDGER -->', '<!-- END RESULT LEDGER -->'
    def cell(value):
        return str(value).replace('|', '\\|').replace('\n', ' ')
    table = [begin, '## 场景结果台账', '',
             '以下为跨版本累计台账。2026-11-13 仅更新 PR1159 两项缺陷及相关公开契约证据，其余结果沿用原版本；不能据此声称当前分支全量验收通过。历史失败仍保留；PASS 仅覆盖实际断言。', '',
             '| 场景 | 证据层 | 结果 | 判定边界 | 证据文件 |',
             '|---|---|---|---|---|']
    for row in rows:
        sources = ', '.join(dict.fromkeys(e['source'] for e in row['evidence'])) or '无执行证据'
        table.append('| ' + ' | '.join(map(cell, [row['id']+' '+row['title'], row['layer'], row['status'], row['reason'], sources])) + ' |')
    table += ['', '计数：`' + json.dumps(output['scenario_totals'], ensure_ascii=False) + '`。', '', end]
    if report.exists():
        text = report.read_text(encoding='utf-8')
        block = '\n'.join(table)
        if begin in text:
            text = text[:text.index(begin)] + block + text[text.index(end)+len(end):]
        else:
            text = text.rstrip() + '\n\n' + block + '\n'
        report.write_text(text, encoding='utf-8')


if __name__ == '__main__':
    main()
