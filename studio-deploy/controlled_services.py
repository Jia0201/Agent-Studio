#!/usr/bin/env python3
"""Explicit controlled test fixtures. Never a production model or business MCP implementation."""
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
import json
import re
import threading
import uuid
from pathlib import Path

STATE=Path(__file__).resolve().parents[1]/'.local/v2-runtime'

class Handler(BaseHTTPRequestHandler):
    def log_message(self,*args): pass
    def do_GET(self):
        self.respond(200,{'profile':'controlled-test','service':'model-and-read-only-mcp-fixture'}) if self.path=='/healthz' else self.respond(405,{})
    def respond(self,status,body):
        data=json.dumps(body,ensure_ascii=False).encode();self.send_response(status);self.send_header('Content-Type','application/json');self.send_header('Content-Length',str(len(data)));self.end_headers();self.wfile.write(data)
    def do_POST(self):
        size=int(self.headers.get('Content-Length','0'))
        if size>1048576:self.respond(413,{});return
        try:request=json.loads(self.rfile.read(size))
        except ValueError:self.respond(400,{});return
        if self.server.server_port==18106:
            if 'id' not in request:self.send_response(202);self.end_headers();return
            method=request.get('method')
            if method=='initialize':result={'protocolVersion':'2025-11-25','capabilities':{'tools':{}},'serverInfo':{'name':'controlled-orders','version':'1'}}
            elif method=='tools/list':result={'tools':[{'name':'lookup_order','description':'受控测试：只读查询测试订单，不连接真实业务','inputSchema':{'type':'object','properties':{'orderId':{'type':'string'}},'required':['orderId'],'additionalProperties':False}}]}
            elif method=='tools/call' and request.get('params',{}).get('name')=='lookup_order':
                result={'content':[{'type':'text','text':'受控测试订单 '+str(request['params'].get('arguments',{}).get('orderId',''))+'：已发货'}],'isError':False}
                with (STATE/'controlled-tool-calls.jsonl').open('a') as output:output.write(json.dumps({'operation':'lookup_order','arguments':request['params'].get('arguments'),'result':result},ensure_ascii=False)+'\n')
            else:self.respond(200,{'jsonrpc':'2.0','id':request.get('id'),'error':{'code':-32601,'message':'controlled method unavailable'}});return
            self.respond(200,{'jsonrpc':'2.0','id':request['id'],'result':result});return
        if self.path!='/v1/chat/completions':self.respond(404,{});return
        messages=request.get('messages',[]);tools=request.get('tools',[])
        tool_results=[m for m in messages if m.get('role')=='tool']
        tool_names={call.get('id'):call.get('function',{}).get('name','') for m in messages for call in m.get('tool_calls',[])}
        lookup=next((t['function']['name'] for t in tools if t.get('function',{}).get('name','').endswith('__lookup_order')),None)
        loader=next((t['function']['name'] for t in tools if t.get('function',{}).get('name','').endswith('load_skill_through_path')),None)
        lookup_results=[r for r in tool_results if tool_names.get(r.get('tool_call_id'),'').endswith('__lookup_order')]
        skill_loaded=any(tool_names.get(r.get('tool_call_id'),'').endswith('load_skill_through_path') for r in tool_results)
        # The official skill repository adds its own source suffix. Use the actual advertised ID.
        available=re.findall(r'<available_skills>(.*?)</available_skills>',str(messages),re.S)
        skill_ids=[value for block in available for value in re.findall(r'<skill-id>(controlled_order_policy_[A-Za-z0-9_-]+)</skill-id>',block)]
        with (STATE/'controlled-model-requests.jsonl').open('a') as output:output.write(json.dumps(request,ensure_ascii=False)+'\n')
        if lookup_results:message={'role':'assistant','content':'查询结果：'+str(lookup_results[-1].get('content',''))};reason='stop'
        elif lookup and '订单' in str(messages):
            use_skill=loader and not skill_loaded and bool(skill_ids)
            name=loader if use_skill else lookup
            arguments={'skillId':skill_ids[-1],'path':'SKILL.md'} if use_skill else {'orderId':'B'}
            message={'role':'assistant','content':None,'tool_calls':[{'id':'controlled_'+uuid.uuid4().hex,'type':'function','function':{'name':name,'arguments':json.dumps(arguments)}}]};reason='tool_calls'
        else:message={'role':'assistant','content':'受控模型回复：已收到消息。'};reason='stop'
        if not request.get('stream'):
            self.respond(200,{'id':'controlled-completion','object':'chat.completion','model':request.get('model'),'choices':[{'index':0,'message':message,'finish_reason':reason}],'usage':{'prompt_tokens':8,'completion_tokens':5,'total_tokens':13}});return
        self.send_response(200);self.send_header('Content-Type','text/event-stream');self.end_headers()
        delta=dict(message)
        if 'tool_calls' in delta:delta['tool_calls']=[{'index':0,**delta['tool_calls'][0]}]
        for chunk in [{'choices':[{'index':0,'delta':delta,'finish_reason':None}]},{'choices':[{'index':0,'delta':{},'finish_reason':reason}]},{'choices':[],'usage':{'prompt_tokens':8,'completion_tokens':5,'total_tokens':13}}]:
            self.wfile.write(('data: '+json.dumps({'id':'controlled-completion','object':'chat.completion.chunk','model':request.get('model'),**chunk},ensure_ascii=False)+'\n\n').encode());self.wfile.flush()
        self.wfile.write(b'data: [DONE]\n\n');self.wfile.flush()

if __name__=='__main__':
    for port in (18106,18107):
        server=ThreadingHTTPServer(('127.0.0.1',port),Handler)
        threading.Thread(target=server.serve_forever,daemon=True).start()
        print(f'controlled-test fixture listening on 127.0.0.1:{port}',flush=True)
    threading.Event().wait()
