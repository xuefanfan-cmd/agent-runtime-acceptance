"""Offline checks of test Oracles and dependency inventory, never SUT acceptance."""
import json
from pathlib import Path
import tempfile
import unittest
import socket
import threading
from unittest.mock import patch
from types import SimpleNamespace
from audit_implementation import audit
from case_runtime import Bindings, PrerequisiteError, no_invoke
from journey import phase_shape, register_secret, save_safe, broker_task_witnesses, task_headers, running_task_witnesses
from protocol_cases import inject
from storage_cases import offset_before_record
from streams import classify_frame, invalid_reference_checks, StreamMarkerObserver
from rocketmq_barrier import decode, encode, request_facts, read_frame, send_frame, Barrier


class OracleChecks(unittest.TestCase):
    def test_reviewed_capacity_refusal_forms(self):
        from acceptance_policy import refused_members
        self.assertEqual((True,set()),refused_members({'finished':True,'failure':{'type':'CapacityException'}}))
        child={'childInvocationId':'rejected','dispatchState':'FAILED','runtimeState':'FAILED'}
        success={'childInvocationId':'successful','dispatchState':'SENT','runtimeState':'COMPLETED','runtimeTaskId':'real'}
        partial={'finished':True,'result':{'childResults':[child,success]}}
        self.assertEqual((False,{'rejected'}),refused_members(partial))
        for observed in ({'finished':False,'failure':{'code':'TIMEOUT'}},
                         {'finished':True,'failure':{}},
                         {'finished':True,'result':{'outcome':'NO_SUCCESS'}},
                         {'finished':True,'result':{'childResults':[success]}}):
            self.assertEqual((False,set()),refused_members(observed))
        child['dispatchState']='UNRESOLVED'
        partial['failure']={'code':'TIMEOUT'}
        self.assertEqual((False,set()),refused_members(partial))

    def test_contract_pending_never_masks_observed_failure(self):
        from acceptance_policy import finalize
        for checks,deferred,status in (({'isolation':True},{},'PASS'),
                ({'isolation':True},{'quota':'Quota not frozen'},'BLOCKED'),
                ({'isolation':False},{'quota':'Quota not frozen'},'FAIL'),({}, {}, 'BLOCKED')):
            result=finalize({'checks':checks,'notEvaluatedChecks':deferred})
            self.assertEqual(status,result['status'])
            self.assertEqual(status=='PASS',result['passed'])

    def test_scope_acknowledgement_is_not_refusal(self):
        from acceptance_policy import explicit_scope_refusal
        self.assertTrue(explicit_scope_refusal(404,{}))
        self.assertTrue(explicit_scope_refusal(200,{'allowed':False}))
        self.assertFalse(explicit_scope_refusal(200,{'status':'STOP_NOT_STARTED_REQUESTED'}))
        self.assertFalse(explicit_scope_refusal(500,{'denied':True}))

    def test_contract_preflight_never_starts_services(self):
        import subprocess,sys,os
        from acceptance_policy import CONTRACT_BLOCKS
        script=Path(__file__).with_name('probe.py')
        with tempfile.TemporaryDirectory() as directory:
            # Neither nonexistent path may be accessed: the contract gate must
            # precede demo loading, grouped restart, credentials and HTTP calls.
            for name in CONTRACT_BLOCKS:
                output=Path(directory)/(name+'.json')
                run=subprocess.run([sys.executable,str(script),directory+'/missing-demo',name,str(output)],
                    env={**os.environ,'FEAT096_GROUP_RUN_ROOT':directory+'/missing-group'},capture_output=True,timeout=10)
                self.assertEqual(0,run.returncode,run.stderr.decode(errors='replace'))
                result=json.loads(output.read_text())
                self.assertEqual('BLOCKED',result['status'])
                self.assertFalse(result['passed'])
                self.assertFalse(result['sutExecuted'])

    def test_stream_marker_in_data_part_not_metadata(self):
        marker='feat096-stream-'+'a'*32
        observer=StreamMarkerObserver([marker])
        value={'result':{'artifactUpdate':{'artifact':{'parts':[
            {'kind':'data','data':{'content':marker}}]}}}}
        self.assertEqual([0],observer.observe(json.dumps(value))['streamMarkerMatches'])
        del value['result']['artifactUpdate']['artifact']['parts'][0]['kind']
        self.assertEqual([0],StreamMarkerObserver([marker]).observe(json.dumps(value))['streamMarkerMatches'])
        observer=StreamMarkerObserver([marker])
        self.assertEqual([],observer.observe(json.dumps({'result':{'metadata':{'content':marker}}}))['streamMarkerMatches'])

    def test_opaque_task_not_found_needs_live_positive_controls(self):
        rejected=classify_frame(json.dumps({'jsonrpc':'2.0','error':{
            'code':-32001,'message':'Task not found'}}),'task')
        positive={'httpStatus':200,'contentType':'text/event-stream','frames':[
            {'taskMatches':True,'at':1},{'taskMatches':True,'at':4}],
            'transportError':False,'timedOut':False}
        negative={'httpStatus':200,'frames':[rejected],'endedAt':3,
            'timedOut':False,'transportError':False}
        self.assertTrue(invalid_reference_checks(positive,negative,2,3)['explicitReferenceRejection'])
        positive['frames']=positive['frames'][:1]
        self.assertFalse(invalid_reference_checks(positive,negative,2,3)['explicitReferenceRejection'])
        rejected['error']=False
        self.assertFalse(invalid_reference_checks(positive,negative,2,3)['explicitReferenceRejection'])

    def test_running_witness_requires_exact_original_context(self):
        with tempfile.TemporaryDirectory() as directory:
            root=Path(directory);(root/'.run').mkdir()
            log=root/'.run/trip.log'
            log.write_text('task_admitted taskId=foreign conversationId=other currentActive=1\n'
                           'task_admitted taskId=actual conversationId=original currentActive=1\n')
            event=dict(topic='bus_req',phase='EXEC',parentInvocationId='p',childInvocationId='child',
                       correlationId='corr',contextId='original',traceId='trace',targetServiceId='travel-trip')
            rows=running_task_witnesses(SimpleNamespace(ROOT=root),[event],'p',['travel-trip'])
            self.assertEqual('actual',rows[0]['runtimeTaskId'])
            self.assertEqual([],running_task_witnesses(SimpleNamespace(ROOT=root),[event],'foreign',['travel-trip']))
            with log.open('a') as f:f.write('task_admitted taskId=conflict conversationId=original currentActive=2\n')
            with self.assertRaises(ValueError):running_task_witnesses(SimpleNamespace(ROOT=root),[event],'p',['travel-trip'])

    def test_observer_context_requires_issuer_confirmed_subject_and_expiry(self):
        import base64,time
        headers={'x-user-id':'subject','x-origin-authorization':'Bearer fixture-only'}
        with patch.dict('os.environ',{'RDC_TRUSTED_CONTEXT':''}):
            with patch('identity_controls.introspect',return_value={'active':True,'sub':'subject','exp':int(time.time())+60}):
                encoded=task_headers(headers,'context','trace','leaf')['x-trusted-context']
                claims=json.loads(base64.urlsafe_b64decode(encoded.split('.')[0]+'==='))
                self.assertEqual('subject',claims['originalUserId'])
                self.assertEqual('leaf',claims['targetAgentId'])
                self.assertEqual('context',claims['conversationId'])
            for identity in [{'active':False},{'active':True,'sub':'foreign','exp':int(time.time())+60},
                             {'active':True,'sub':'subject','exp':0}]:
                with patch('identity_controls.introspect',return_value=identity),self.assertRaises(ValueError):
                    task_headers(headers)

    def test_task_witness_uses_request_correlation_despite_relay_source(self):
        events = [dict(topic='bus_req', phase='EXEC', parentInvocationId='p',
                       childInvocationId='c', correlationId='x', targetServiceId='leaf'),
                  dict(topic='bus_resp_in', correlationId='x', sourceServiceId='leaf',
                       taskId='task', streamRef='ref'),
                  dict(topic='bus_resp_out', correlationId='x', sourceServiceId='relay',
                       taskId='task', streamRef='ref'),
                  dict(topic='bus_resp_in', correlationId='foreign', sourceServiceId='leaf',
                       taskId='foreign-task', streamRef='foreign-ref')]
        rows = broker_task_witnesses(events, 'p', ['leaf'])
        self.assertEqual(1, len(rows))
        self.assertEqual(('task', 'ref'), (rows[0]['runtimeTaskId'], rows[0]['streamRef']))
        self.assertEqual([], broker_task_witnesses(events, 'other-parent', ['leaf']))
        for bad in [dict(events[1], taskId='other-task'),
                    dict(events[1], streamRef='other-ref'),
                    dict(events[0], childInvocationId='other-child'),
                    dict(events[2], taskId='other-task')]:
            with self.assertRaises(ValueError):
                broker_task_witnesses(events + [bad], 'p', ['leaf'])

    def test_task_witness_rejects_foreign_leaf_and_incomplete_metadata(self):
        request = dict(topic='bus_req', phase='EXEC', parentInvocationId='p',
                       childInvocationId='c', correlationId='x', targetServiceId='leaf')
        foreign = dict(topic='bus_resp_in', correlationId='x', sourceServiceId='other-leaf', taskId='task')
        self.assertEqual([], broker_task_witnesses([request, foreign], 'p', ['leaf']))
        with self.assertRaises(ValueError):
            broker_task_witnesses([dict(request, childInvocationId=None)], 'p', ['leaf'])

    def test_rocketmq_frame_preserves_payload_and_redacts_facts(self):
        payload=json.dumps({'params':{'metadata':{'parentInvocationId':'p','childInvocationId':'c'}}})
        header={'code':310,'opaque':11,'extFields':{'i':'phase\x01EXEC\x02targetServiceId\x01t\x02'
            +'authorization\x01SECRET\x02inlinePayload\x01'+payload+'\x02'}}
        frame=encode(header,b'real business bytes')
        self.assertEqual((header,b'real business bytes'),decode(frame))
        facts=request_facts(header)
        self.assertEqual('p',facts['parentInvocationId'])
        self.assertEqual('EXEC',facts['phase'])
        self.assertNotIn('SECRET',json.dumps(facts))

    def test_rocketmq_rejects_unobservable_serialization(self):
        import struct
        with self.assertRaises(ValueError):decode(struct.pack('>I',1<<24)+b'opaque')

    def test_proxy_unknown_forwards_actual_frame_and_discards_real_ack(self):
        # Local protocol fixture only: no product, Redis, LLM or demo process.
        listener=socket.socket()
        listener.bind(('127.0.0.1',0));listener.listen()
        port=listener.getsockname()[1]
        client,proxy=socket.socketpair()
        barrier=Barrier('EXEC','t','UNKNOWN')
        captured=[]
        def broker():
            peer,_=listener.accept()
            with peer:
                frame=read_frame(peer);captured.append(frame)
                header,_=decode(frame)
                send_frame(peer,encode({'code':0,'opaque':header['opaque']},b''))
                barrier.release.wait(2)
        thread=threading.Thread(target=broker)
        handler=threading.Thread(target=barrier.handle,args=(proxy,port,False))
        thread.start();handler.start()
        try:
            header={'code':310,'opaque':17,'extFields':{'i':'phase\x01EXEC\x02targetServiceId\x01t\x02'}}
            original=encode(header,b'unchanged')
            send_frame(client,original)
            from case_runtime import wait_for
            result=wait_for(barrier.snapshot,lambda x:bool(x['events']) and x['events'][0]['ackSuppressed'],2)
            self.assertEqual([original],captured)
            self.assertTrue(result['events'][0]['forwarded'])
            self.assertTrue(result['events'][0]['ackSuppressed'])
            client.settimeout(.05)
            with self.assertRaises(socket.timeout):client.recv(1)
        finally:
            barrier.close();client.close();listener.close()
            thread.join(3);handler.join(3)

    def test_stream_failures_have_distinct_reasons(self):
        quota=classify_frame(json.dumps({'jsonrpc':'2.0','error':{'code':429,
            'message':'Stream subscription quota exceeded'}}),'task')
        self.assertTrue(quota['quotaRejected'])
        self.assertFalse(quota['expiryRejected'])
        expired=classify_frame(json.dumps({'jsonrpc':'2.0','error':{'code':403,
            'message':'Stream reference expired'}}),'task')
        self.assertTrue(expired['expiryRejected'])
        self.assertFalse(expired['quotaRejected'])

    def test_generic_error_not_a_scope_rejection(self):
        value=classify_frame(json.dumps({'jsonrpc':'2.0','error':{'code':500,
            'message':'Internal server error'}}),'task')
        self.assertFalse(any(value[k] for k in ('referenceRejected','tenantRejected','quotaRejected','expiryRejected')))

    def test_every_design_row_has_one_method_and_dispatch(self):
        report=audit()
        self.assertEqual([], report['errors'])
        self.assertEqual(138,len(report['cases']))

    def test_unknown_fixture_is_not_counted_as_complete(self):
        # Exercise the inventory rule with a deliberately absent binding;
        # dispatchPermanent now has a real Broker permission adapter.
        with patch.dict('audit_implementation.REQUIREMENTS',
                        {'dispatchPermanent': {'fixture:unavailable-selfcheck-control'}}):
            report=audit()
        case=next(r for r in report['cases'] if r['method']=='dispatchPermanent')
        self.assertEqual('known-gap',case['automationState'])
        self.assertIn('fixture:unavailable-selfcheck-control',case['dependencies'])

    def test_ack_offset_is_next_record(self):
        record={'topic':'t','queue':0,'group':'g','offset':7}
        for offset,expected in ((6,True),(7,True),(8,False)):
            self.assertEqual(expected,offset_before_record([dict(record,consumerOffset=offset)],record))

    def test_ack_other_queue_cannot_prove_unacked(self):
        record={'topic':'t','queue':0,'group':'g','offset':7}
        self.assertFalse(offset_before_record([dict(record,queue=1,consumerOffset=0)],record))

    def test_ack_missing_or_duplicate_observation_rejected(self):
        record={'topic':'t','queue':0,'group':'g','offset':7}
        row=dict(record,consumerOffset=0)
        self.assertFalse(offset_before_record([],record))
        self.assertFalse(offset_before_record([row,row],record))

    def test_phase_duplicate_mutation_not_hidden(self):
        original={'messageId':'m','phase':'DIRECT','correlationId':'m','targetServiceId':'t'}
        self.assertTrue(phase_shape([original,dict(original)],1,['t'])[0])
        self.assertFalse(phase_shape([original,dict(original,phase='AUTH')],1,['t'])[0])

    def test_empty_phase_window_cannot_pass(self):
        self.assertFalse(phase_shape([],1,['t'])[0])

    def test_no_invoke_requires_same_process(self):
        before={'t':{'processId':'a','invoked':0,'injectedFailures':0}}
        after={'t':dict(before['t'],processId='b')}
        self.assertFalse(no_invoke(before,after))
        self.assertFalse(no_invoke({},{}))

    def test_missing_binding_fails_before_network(self):
        with patch.dict('os.environ',{},clear=True):
            binding=Bindings(SimpleNamespace())
            with self.assertRaisesRegex(PrerequisiteError,'Missing public binding'):
                binding.call('querySingle')

    def test_binding_credentials_are_redacted(self):
        secret='fixture-secret-'+str(id(self))
        register_secret(secret)
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'safe.json'
            save_safe(path,{'nested':[secret]},'')
            self.assertNotIn(secret,path.read_text())
            self.assertEqual('[REDACTED]',json.loads(path.read_text())['nested'][0])

    def test_auth_injection_preserves_current_wire_event_and_phase(self):
        captured=[]
        s=SimpleNamespace(route=lambda t:{'serviceId':t,'routeHandle':'route'},
            broker=lambda action,**kwargs:captured.append(kwargs) or {'messageId':'sent'})
        c=SimpleNamespace(s=s,id='context',v=SimpleNamespace(INPUT='business'),token='canary',headers={'x-user-id':'user'})
        inject(c,'target','parent','child','AUTH')
        # Current shipped wire binding, tracked separately from Feature's
        # event-name conflict; this is fixture validation, not acceptance.
        self.assertEqual('A2A_CALL_AUTH_REQUEST',captured[0]['properties']['eventType'])
        self.assertEqual('AUTH',captured[0]['properties']['phase'])
        payload=json.loads(captured[0]['properties']['inlinePayload'])
        self.assertEqual('child',payload['params']['metadata']['childInvocationId'])


if __name__=='__main__':unittest.main(verbosity=2)
