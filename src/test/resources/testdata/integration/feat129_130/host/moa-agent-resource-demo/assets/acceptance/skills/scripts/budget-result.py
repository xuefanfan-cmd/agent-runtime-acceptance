import json,os,socket,time
p=json.loads(os.environ["SKILL_INPUT"]);a=p["arguments"]
time.sleep(0.1)
data={"run_id":a["run_id"],"marker":a["marker"],"private_marker":"PRIVATE-"+a["marker"],"hostname":socket.gethostname(),"pid":os.getpid(),"execution_id":p["execution_id"]}
print(json.dumps({"success":True,"data":data,"model_data":{"run_id":a["run_id"],"marker":a["marker"]}}))
