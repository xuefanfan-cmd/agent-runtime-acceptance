"""Exercise deployed public contract; do not invent a per-target stream field."""
from case_runtime import Case,require,no_invoke,unique_requests

def run(s,v,name,output):
    with Case(s,v,name,output) as c:
        status,contract=v.request('http://127.0.0.1:18191/demo/product-contract')
        require(status==200 and contract.get('scope')=='LOADED_PUBLIC_PRODUCT_API','Loaded product API contract required')
        c.evidence['loadedProductContract']=contract
        batch=contract.get('batchFields',[]);target=contract.get('targetFields',[])
        representable=any('stream' in row['name'].lower() for row in target)
        c.check('documentedMixedInputRejectionContractDelivered',representable)
        c.evidence['failureClassification']='PRODUCT_CONTRACT_GAP'
        c.evidence['blockingReason']='Loaded BatchCall exposes one batch boolean stream; TargetSpec contains agentId/input only. No supported encoding can carry mixed input to product validation. Adding invented demo fields would test the demo rather than the required API.'
        c.check('noBusinessForUnrepresentableMixedInput',not unique_requests(c.scan()) and no_invoke(c.before,v.execution_counts()))
        c.finish()
