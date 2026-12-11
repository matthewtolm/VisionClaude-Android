import test from 'node:test';
import assert from 'node:assert/strict';
import { authorized,isJpeg } from './server.mjs';
test('reject missing or incorrect credentials',()=>{
 const token='a'.repeat(32);
 assert.equal(authorized(undefined,token),false);
 assert.equal(authorized('Bearer '+token,token),true);
 assert.equal(authorized('Bearer '+'b'.repeat(32),token),false);
 assert.equal(authorized('Bearer short','short'),false);
});
test('JPEG marker validation',()=>{
 assert.equal(isJpeg(Buffer.from([255,216,255,217])),true);
 assert.equal(isJpeg(Buffer.from('invalid')),false);
});
