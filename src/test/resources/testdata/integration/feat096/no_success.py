"""Original batch combines real failed business, callee rejection, and execution cancellation."""
import json,time,uuid
from case_runtime import Case,require,wait_for,states
from owned_restart import restart
from journey import broker_task_witnesses,task_evidence,task_headers

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver;transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'hotel',driver.owned('hotel'),transitions,callee_limit=0))
        restart(driver,s.ROOT,'hotel',driver.owned('hotel'),transitions,reject_all=True)
        # hotel-alt loads the same rebuilt business demo with normal configuration.
        restart(driver,s.ROOT,'hotel-alt',driver.owned('hotel-alt'),transitions)
        c.before=v.execution_counts();c.baseline()
        # The supported zero-capacity setting produces real admission rejection
        # without waiting behind a held task in the same delivery queue.
        log_start=(s.ROOT/'.run/hotel.log').stat().st_size
        c.hold(targets=[c.targets[0]],action='fail')
        submitted=c.submit(timeout=240000,body={'contextId':'cancel-'+c.id})
        final=c.await_finished(submitted,260)
        query=c.query(submitted);events=c.scan()
        witnesses=broker_task_witnesses(events,submitted['parentInvocationId'],c.targets)
        tasks=task_evidence(s,v,witnesses,c.headers)
        c.evidence['originalActualTasks']=tasks
        actual={x['target']:x['task'].get('status',{}).get('state') for x in tasks}
        rejections=[e for e in events if e.get('parentInvocationId')==submitted['parentInvocationId']
            and e.get('targetServiceId') in {'travel-mainplan',c.targets[1]} and
            any(word in str(e) for word in ('REJECTED','OVERLOADED','CONCURRENCY','RESOURCE_EXHAUSTED'))]
        c.evidence['originalRejectionEvidence']=rejections
        require(actual.get(c.targets[0])=='TASK_STATE_FAILED' and actual.get(c.targets[2])=='TASK_STATE_CANCELED',
            'Real business failure and cancellation must be witnessed independently')
        with (s.ROOT/'.run/hotel.log').open('rb') as stream:
            stream.seek(log_start);tail=stream.read().decode('utf-8',errors='replace')
        c.evidence['realZeroCapacityRejection']=any('task_rejected' in line and
            'conversationId=cancel-'+c.id in line and 'businessCode=CONCURRENCY_LIMIT_REACHED' in line
            for line in tail.splitlines())
        require(c.evidence['realZeroCapacityRejection'] or bool(rejections),'Actual original callee rejection required')
        c.check('calleeRejectsWhileSaturated',True)
        # FEAT §6.3 preserves states of actual Tasks. Admission rejection before
        # a Task exists does not establish a TASK_STATE_REJECTED Task, and FEAT
        # does not prescribe that mapping. §6.5 only requires a visible failed child.
        observed = {x.get('targetAgentId'): x for x in query.get('childResults', [])}
        c.check('actualTaskTerminalStatesPreserved', all(
            observed.get(target, {}).get('runtimeState') == value.removeprefix('TASK_STATE_')
            for target, value in actual.items()))
        rejected_child = observed.get(c.targets[1], {})
        c.check('admissionFailureVisible', rejected_child.get('runtimeState') in {'FAILED','REJECTED'}
            or bool(rejected_child.get('failure')))
        c.check('noSuccessAggregate',query.get('lifecycle')=='SETTLED' and query.get('outcome')=='NO_SUCCESS')
        c.stable_query(query,submitted['parentInvocationId'])
        c.finish()
