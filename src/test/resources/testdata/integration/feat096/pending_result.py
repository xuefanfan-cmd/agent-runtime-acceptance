"""Restart caller while original real leaf Tasks are held, then release results."""
from case_runtime import Case, require, children, unique_requests
from journey import task_evidence, completed_task_associations


def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        c.baseline()
        c.hold()
        submitted=c.submit(timeout=180000)
        parent=submitted['parentInvocationId']
        original,witnesses=c.working_witnesses(submitted)
        witness_by_target={row['targetAgentId']:row for row in witnesses}
        before=c.scan()
        original_requests=unique_requests(before)
        from journey import phase_shape
        require(phase_shape(original_requests,3,c.targets)[0], 'Original AUTH/EXEC must precede restart')
        checkpoint=s.broker('checkpoint')
        before_counts=v.execution_counts()
        c.restart_caller()
        recovered=c.query(submitted)
        c.check('originalPendingRecovered', recovered.get('parentInvocationId') == parent
            and [(x.get('targetAgentId'), x.get('childInvocationId')) for x in recovered.get('childResults', [])]
            == [(x.get('targetAgentId'), x.get('childInvocationId')) for x in original.get('childResults', [])])
        c.release()
        final=c.await_query(submitted,lambda q:q.get('lifecycle')=='SETTLED',140)
        c.stable_query(final,parent)
        actual=task_evidence(s,v,witnesses,c.headers)
        c.evidence['originalActualTasks']=actual
        c.check('originalResultsReconcile',completed_task_associations(final.get('childResults',[]),actual,c.targets)
            and all(children(final).get(t,{}).get('childInvocationId')==witness_by_target[t]['childInvocationId']
                and children(final)[t].get('runtimeTaskId')==witness_by_target[t]['runtimeTaskId'] for t in c.targets))
        scan=s.broker('scan',checkpoint=checkpoint)
        require(scan.get('complete') is True,'Complete restart interval required')
        c.evidence['afterRestartEvents']=scan['events']
        c.check('noBusinessResubmission',not unique_requests(scan['events']))
        after=v.execution_counts()
        c.check('noNewInvoke',all(after[t]['processId']==before_counts[t]['processId']
            and after[t]['invoked']==before_counts[t]['invoked'] for t in c.targets))
        c.finish()
