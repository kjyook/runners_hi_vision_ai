import test from "node:test";
import {preparedCases,compareToPreservedSource} from "./support/study-interval-oracle.mjs";
for(const item of preparedCases())test("compact intervals agree with preserved raw A oracle: "+item.name,()=>{compareToPreservedSource(item);});
