"""Saturate the three actual runtime semaphore lanes and preserve real Bus behavior."""
from case_runtime import Case,require,wait_for
from owned_restart import restart
from journey import task_evidence,broker_task_witnesses

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        driver=s.lifecycle_driver;transitions=c.evidence.setdefault('transitions',[])
        c.restorers.append(lambda:restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions,lane_limit=0))
        restart(driver,s.ROOT,'trip',driver.owned('trip'),transitions,lane_limit=1)
        c.before=v.execution_counts();c.baseline()
        def control(lane,action):
            status,result=v.request('http://127.0.0.1:18192/demo/concurrency-lanes',{'lane':lane,'action':action})
            require(status==200 and result.get('scope')=='ACTUAL_PRODUCT_GUARD','Actual lane control required')
            return result
        observations=[]
        for lane in ('PAYLOAD','BRIDGE','PROJECTION'):
            try:
                require(control(lane,'hold').get('held'),'Actual lane semaphore not held')
                own=control(lane,'probe')
                others={other:control(other,'probe') for other in ('PAYLOAD','BRIDGE','PROJECTION') if other!=lane}
                observations.append({'lane':lane,'sameLane':own,'otherLanes':others})
                c.check(lane+'RejectsWhenFull',own.get('accepted') is False and own.get('reason')=='BUS_BACKPRESSURE_'+lane)
                c.check(lane+'DoesNotBlockOtherLanes',all(x.get('accepted') for x in others.values()))
            finally:control(lane,'release')
            require(wait_for(lambda:control(lane,'probe'),lambda x:x.get('accepted'),3).get('accepted'),'Lane not released')
        c.evidence['actualLaneProbes']=observations
        submitted=c.submit(timeout=240000);c.await_finished(submitted,260)
        witnesses=broker_task_witnesses(c.scan(),submitted['parentInvocationId'],c.targets)
        tasks=task_evidence(s,v,witnesses,c.headers);c.evidence['actualTasksAfterLaneRelease']=tasks
        c.check('realFanoutCompletesWithOriginalGuards',len(tasks)==3 and all(t['task'].get('status',{}).get('state')=='TASK_STATE_COMPLETED' for t in tasks))
        c.finish()
