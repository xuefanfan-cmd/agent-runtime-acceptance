"""Durability, save-before-ACK, dead-letter and retention external contracts."""
import json
from case_runtime import Case, require, wait_for, unique_requests, no_invoke, children

CASES = {'storeAdmissionRestart', 'storeExecWrite', 'storeRedisCrashBoundary',
         'ackCallerSaveFailure', 'ackCalleeSaveFailure', 'bufferTtlDeadLetter',
         'bufferDeadLetterFailure', 'tokenTerminalCleanup', 'tokenUnresolvedRetention'}


def offset_before_record(offsets, record):
    """Broker committed offset is the next record: <= record offset is unacknowledged."""
    matches = [q for q in offsets if q.get('topic') == record.get('topic')
               and q.get('queue') == record.get('queue') and q.get('group') == record.get('group')]
    return len(matches) == 1 and isinstance(matches[0].get('consumerOffset'), int) and (
        matches[0]['consumerOffset'] <= record['offset'])


def run_deadletter(s, v, name, output):
    from buffer_match import run
    return run(s,v,output,case=name)
    # Previous adapter-only specification retained below for its Oracle contract.
    with Case(s, v, name, output) as c:
        c.baseline()
        c.binding.need('pendingRead.arm', 'pendingRead.observe', 'pendingRead.restore',
                       'deadLetters', 'consumerOffsets', 'deadLetterAckHistory')
        if name == 'bufferDeadLetterFailure':
            c.binding.need('deadLetterWrite.arm', 'deadLetterWrite.observe', 'deadLetterWrite.restore')
        ttl = c.binding.value('pendingResponseTtlSeconds')
        require(isinstance(ttl, (int, float)) and 0 < ttl <= 45, 'Bounded real response buffer TTL required')
        from contextlib import nullcontext
        with c.control('pendingRead') as pending:
            submitted = c.submit()
            hit = wait_for(pending, lambda x: x.get('unmatchedRecord') is not None, 45)
            record = hit.get('unmatchedRecord', {})
            require(record.get('parentInvocationId') == submitted['parentInvocationId']
                    and all(k in record for k in ('topic','queue','offset','group','childInvocationId','bufferedAtMillis')),
                    'Actual unmatched original response required')
            c.evidence['unmatchedRecord'] = record
            context = c.control('deadLetterWrite') if name == 'bufferDeadLetterFailure' else nullcontext()
            with context as fault:
                wait_for(__import__('time').time,
                    lambda now: now*1000 > record['bufferedAtMillis'] + ttl*1000, ttl+2)
                if fault:
                    write = wait_for(fault, lambda x: x.get('rejectedWrites',0)>0, 15)
                    require(write.get('rejectedWrites',0)>0, 'Dead-letter write fault not hit')
                    offsets = c.binding.call('consumerOffsets', group=record['group'], topic=record['topic'])
                    c.check('failedDeadLetterNotAcked', offset_before_record(offsets['queues'], record))
            letters = wait_for(lambda: c.binding.call('deadLetters', parent=submitted['parentInvocationId']),
                lambda x: bool(x.get('records')), 30)
            matches = [x for x in letters.get('records', []) if x.get('parentInvocationId') == record['parentInvocationId']
                       and x.get('childInvocationId') == record['childInvocationId']]
            c.evidence['deadLetters'] = letters
            c.check('reliableDeadLetterWithOriginalAssociation', bool(matches)
                    and all(x.get('durable') is True and x.get('reason') for x in matches))
            history = c.binding.call('deadLetterAckHistory', parent=record['parentInvocationId'],
                child=record['childInvocationId'],topic=record['topic'],queue=record['queue'],offset=record['offset'],
                group=record['group'])
            c.evidence['deadLetterAckHistory']=history
            # Observation time after the fact cannot establish save-before-ACK.
            # Require the actual committed-offset transition and durable save event.
            commits=history.get('commits',[])
            c.check('noAckBeforeDurableDeadLetter',history.get('complete') is True and bool(matches)
                and bool(commits) and all(isinstance(x.get('persistedAtMillis'),int) for x in matches)
                and all(isinstance(x.get('atMillis'),int) and isinstance(x.get('consumerOffset'),int)
                    and (x['consumerOffset']<=record['offset'] or
                         x['atMillis']>=min(m['persistedAtMillis'] for m in matches)) for x in commits)
                and any(x.get('consumerOffset',-1)>record['offset'] for x in commits))
        c.finish()


def run_retention(s, v, name, output):
    with Case(s, v, name, output) as c:
        c.binding.need('credentialRetention')
        policy = c.binding.value('credentialRetentionSeconds')
        require(isinstance(policy, (int, float)) and 0 < policy <= 45, 'Bounded published retention policy required')
        if name == 'tokenTerminalCleanup':
            submitted = c.submit()
            query = c.await_query(submitted, lambda q: q.get('lifecycle') == 'SETTLED')
            require(query.get('lifecycle') == 'SETTLED', 'Real terminal record required')
        else:
            c.binding.need('sendBarrier.arm', 'sendBarrier.observe', 'sendBarrier.restore')
            with c.control('sendBarrier', phase='EXEC', target=c.targets[1], outcome='UNKNOWN') as gate:
                submitted = c.submit()
                hit = wait_for(gate, lambda x: x.get('outcome') == 'UNKNOWN' and x.get('ackSuppressed'), 30)
                require(hit.get('parentInvocationId') == submitted['parentInvocationId'] and hit.get('forwarded'),
                        'Real unknown send required')
                query = c.await_query(submitted, lambda q: any(x.get('dispatchState') == 'UNRESOLVED'
                    for x in q.get('childResults', [])), 30)
                require(any(x.get('dispatchState') == 'UNRESOLVED' for x in query.get('childResults', [])),
                        'Product unresolved state not established')
        parent = submitted['parentInvocationId']
        first = c.binding.call('credentialRetention', parent=parent)
        require(first.get('parentInvocationId') == parent and first.get('credentialPresent') is True,
                'Public credential-retention positive observation required')
        final = wait_for(lambda: c.binding.call('credentialRetention', parent=parent),
            lambda r: r.get('credentialPresent') is False or bool(r.get('disposition')), policy+15)
        after = c.query(submitted)
        c.evidence.update(retentionBefore=first, retentionAfter=final)
        c.check('credentialRetentionBounded', final.get('credentialPresent') is False)
        c.check('nonSensitiveReconciliationPreserved', after.get('parentInvocationId') == parent
                and set(children(after)) == set(children(query)))
        if name == 'tokenUnresolvedRetention':
            c.check('unresolvedDispositionExplicit', bool(final.get('disposition')) and bool(final.get('reason')))
        c.finish()


def run(s, v, name, output):
    if name == 'storeAdmissionRestart':
        from recovery import run_admission_restart
        run_admission_restart(s, v, output)
    elif name in {'ackCallerSaveFailure','ackCalleeSaveFailure'}:
        from ack_cases import run as run_ack
        run_ack(s,v,name,output)
    elif name == 'storeExecWrite':
        from exec_save import run as save_exec
        save_exec(s,v,name,output)
    elif name == 'storeRedisCrashBoundary':
        from redis_crash import run as crash
        crash(s,v,name,output)
    elif name.startswith('buffer'):
        run_deadletter(s,v,name,output)
    else:
        from retention_contract import run as retention
        retention(s,v,name,output)
