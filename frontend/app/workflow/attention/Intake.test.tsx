import assert from 'node:assert/strict';
import {test} from 'node:test';
import React,{act} from 'react';
import {createRoot} from 'react-dom/client';
import {JSDOM} from 'jsdom';
import {attentionApi} from '@/lib/api/attention';
import {ApiError} from '@/lib/api/client';
import {GoalConsent} from './AttentionSettings';

test('intake distinguishes opt-out, missing receipt, slow delivery, refused write and offline read',async()=>{
  const dom=new JSDOM('<div id="root"></div>',{url:'http://localhost'});
  Object.assign(globalThis,{React,window:dom.window,document:dom.window.document,IS_REACT_ACT_ENVIRONMENT:true});
  const root=createRoot(document.getElementById('root')!);
  const text=()=>document.body.textContent??'';
  const click=async(label:string)=>{
    const button=Array.from(document.querySelectorAll('button')).find(b=>b.textContent===label);
    assert.ok(button);
    await act(async()=>{button.click();});
  };
  const original=attentionApi.intake,consent=attentionApi.chatConsent;
  try{
    attentionApi.intake=async()=>({chatEnabled:false,chat:null,desktop:{occurredAt:'2026-12-20T10:00:00Z',receivedAt:'2026-12-20T10:01:00Z'}});
    attentionApi.chatConsent=async()=>{throw new ApiError(403,'DENIED');};
    await act(async()=>root.render(<GoalConsent/>));
    assert.match(text(),/수신 동의 꺼짐/);
    assert.match(text(),/60초 뒤 수신/);
    assert.match(text(),/ChatGPT 목표 보고 수신 기록이 없습니다/);
    await click('동의하고 보고 수신');
    assert.match(text(),/변경 권한이 없습니다/);
    attentionApi.intake=async()=>{throw Error('offline');};
    await click('수신 상태 다시 조회');
    assert.match(text(),/조회하지 못했습니다/);
    assert.doesNotMatch(text(),/수신 동의 꺼짐/);
    attentionApi.intake=async()=>({chatEnabled:true,chat:null,desktop:null});
    await click('수신 상태 다시 조회');
    assert.match(text(),/새 보고 수신 허용/);
    assert.match(text(),/목표 보고 수신 기록이 없습니다/);
    attentionApi.chatConsent=async enabled=>enabled===true;
    await click('새 보고 수신 중지');
    assert.match(text(),/수신 동의 꺼짐/);
  }finally{
    attentionApi.intake=original;
    attentionApi.chatConsent=consent;
    await act(async()=>root.unmount());
    dom.window.close();
  }
});
