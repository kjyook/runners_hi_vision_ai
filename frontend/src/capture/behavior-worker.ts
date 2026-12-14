import { createBehaviorWorkerHandler } from "./model-worker-core.ts";
const scope=globalThis as unknown as {postMessage(value:unknown):void;onmessage:((event:MessageEvent<unknown>)=>void)|null};
const handler=createBehaviorWorkerHandler({post:value=>scope.postMessage(value)});
scope.onmessage=event=>{void handler.receive(event.data);};
