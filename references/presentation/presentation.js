
'use strict';
(() => {
 const slides=[...document.querySelectorAll('.slide')];
 const $=s=>document.querySelector(s);
 const notes=[
  {paragraphs:['러너스 하이가 이미 수집하는 학생별 사진을 활용해 새로운 관리 기능을 제안합니다. 선생님은 정해진 주기마다 먼저 살펴볼 학생과 그 이유를 확인합니다.','이 발표에서는 매일 한 번 제공하는 경험을 기준으로 설명합니다. 실제 비전 AI 연결 없이 제품 흐름을 먼저 확인하는 단계입니다.'],source:'근거: 사용자와 합의한 서비스 컨셉 및 현재 HTML 프로토타입.'},
  {paragraphs:['기존 서비스는 학원이나 학부모가 학생의 학업을 관리하도록 돕습니다. 주요 고객은 학원과 독서실이며, 학생 자리의 카메라로 n초마다 사진을 촬영해 대시보드에 제공합니다.','이번 기능은 학원 선생님이 하루의 관리 대상을 정할 때 활용하도록 제안합니다. 확인 부담 감소는 아직 측정한 결과가 아니며, 해결하려는 과제입니다.'],source:'근거: 사용자가 제공한 기존 서비스 설명. 업무 부담과 효과는 검증할 가설.'},
  {paragraphs:['관찰 기록은 지속적으로 쌓지만 사진마다 선생님에게 보고하지 않습니다. 정해진 시점에 하루의 기록과 최근 며칠의 변화를 묶어 학생별 관리 권고를 제공합니다.','현재 프로토타입에서는 관찰 데모를 재생해도 관리 권고가 즉시 바뀌지 않습니다. 다음 날 브리핑 만들기를 눌렀을 때 새 보고서가 생깁니다. 일정한 주기 중 첫 버전은 매일 한 번으로 설정했습니다.'],source:'근거: 사용자가 명확히 지정한 전달 방식과 프로토타입의 구현 동작. 시간표는 설명용 예시.'},
  {paragraphs:['분석의 입력은 사진에서 관찰할 수 있는 행동입니다. 휴대전화 사용 목적이나 자리 비움의 이유처럼 사진만으로 확인하기 어려운 맥락은 선생님이 보완합니다.','엎드린 자세를 곧바로 수면으로 단정하지 않고, 사진 가림이나 누락은 관리 평가와 구분합니다. 개인정보 이슈는 이번 발표의 검토 범위에서 제외합니다.'],source:'근거: 앞서 정리한 제품 설계 방향. 항목별 인식 성능은 아직 검증하지 않음.'},
  {paragraphs:['프로토타입의 김민준 학생 예시입니다. 관찰 비율은 9월 24일부터 30일까지 5, 7, 6, 8, 17, 27, 34퍼센트입니다.','이전 4일 평균은 6.5퍼센트로 화면에서 약 7퍼센트로 표시했고, 최근 3일 평균은 26퍼센트입니다. 이 데이터는 가상이며 실제 행동 시간이나 집중도에 대한 측정값이 아닙니다.'],source:'근거: runners-high.html의 김민준 예시 데이터. 수치와 평균은 프로토타입과 동일.'},
  {paragraphs:['선생님에게는 확인할 학생, 반복되는 관찰의 근거, 권장 확인 행동이 함께 도착합니다. 교사는 근거를 살펴본 뒤 학생과 상황을 확인합니다.','이 예시에서는 최근 휴대전화 관련 관찰이 반복된 학생에게 학습용 기기 사용 여부와 학습 상황을 확인하도록 권합니다. 미리 알린다는 의미는 누적되는 변화 조짐을 선제적으로 살펴보도록 돕는 것입니다.'],source:'근거: 현재 프로토타입의 관찰 문구와 교사 확인 흐름. 가상 학생 예시.'},
  {paragraphs:['현재 만든 프로토타입의 실제 화면입니다. 24명의 예시 학생을 관리 권고, 관찰 중, 특이 패턴 없음, 기록 부족으로 구분합니다.','학생을 선택하면 최근 7일 추이와 관찰 장면 예시를 볼 수 있고, 선생님이 메모와 확인 완료 상태를 기록할 수 있습니다. 이 화면의 숫자는 운영 실적이 아닙니다.'],source:'이미지: 현재 작업에서 촬영한 runners-high.html 첫 화면. 전체 데이터는 예시.'},
  {paragraphs:['현재 완성한 것은 화면과 사용 흐름을 확인하는 프로토타입입니다. 실제 카메라 입력이나 비전 모델, 서버 기반 예약 발송은 연결하지 않았습니다.','실제 구현에서는 기존 사진 및 좌석 정보를 연결하고, 사진 속 행동을 분석한 뒤 기간별로 집계합니다. 그 결과에 관리 권고 기준을 적용하고 정해진 주기에 브리핑을 생성해야 합니다.'],source:'근거: 현재 프로토타입의 구현 범위와 이후 개발 제안.'},
  {paragraphs:['기대하는 가치는 선생님의 확인 부담을 줄이고 필요한 학생을 제때 살펴보도록 돕는 것입니다. 아직 현장 결과나 성과 수치는 없습니다.','권고의 유용성뿐 아니라 권고가 없던 구간도 표본 검토해야 놓친 상황을 파악할 수 있습니다. 운영 관점에서는 좌석당 분석 비용과 고객의 지불 의향을 함께 확인합니다.'],source:'검증 계획 제안. 모든 기대 효과는 가설이며 외부 시장 수치나 검증 결과를 인용하지 않음.'},
  {paragraphs:['다음 단계에서는 어떤 행동이 얼마나 반복될 때 선생님의 확인이 필요한지 현장과 합의합니다. 실제 좌석 사진으로 분석 가능성을 확인하고, 알림 없이 결과를 기록하는 사전 검증을 진행합니다.','이후 일부 현장에서 일일 브리핑을 제공해 유용성과 확인 부담을 검증합니다. 우선 논의할 것은 전달 주기, 관리 권고 기준, 선생님의 후속 조치입니다.'],source:'향후 추진 순서 제안. 일정과 적용 규모는 아직 확정하지 않음.'}
 ];
 let current=0,toastTimer=null;
 const fromHash=()=>{const match=location.hash.match(/^#slide-(\d+)$/);return match?Math.max(0,Math.min(slides.length-1,Number(match[1])-1)):0;};
 function go(index,writeHash=true){
  current=Math.max(0,Math.min(slides.length-1,index));
  slides.forEach((slide,i)=>{slide.hidden=i!==current;slide.classList.toggle('active',i===current);slide.setAttribute('aria-hidden',String(i!==current));});
  $('#current-number').textContent=String(current+1).padStart(2,'0');$('#previous').disabled=current===0;$('#next').disabled=current===slides.length-1;
  $('#chapter-label').textContent=slides[current].dataset.chapter;$('#progress-fill').style.width=`${(current+1)/slides.length*100}%`;$('.progress').setAttribute('aria-valuenow',String(current+1));
  $('#slide-status').textContent=`${current+1} / ${slides.length}. ${slides[current].dataset.title}`;
  document.title=`${current+1}. ${slides[current].dataset.title} · 러너스 하이`;
  if(writeHash){try{history.replaceState(null,'',`#slide-${current+1}`);}catch{location.hash=`slide-${current+1}`;}}
  if(window.innerWidth<=640)window.scrollTo({top:0,behavior:'auto'});
 }
 function overview(){
  $('#overview-grid').innerHTML=slides.map((slide,i)=>`<button class="overview-item ${i===current?'current':''}" data-slide="${i}" ${i===current?'aria-current="page"':''}><small>${String(i+1).padStart(2,'0')} / ${slide.dataset.chapter}</small><strong>${slide.dataset.title}</strong></button>`).join('');
  $('#overview-dialog').showModal();
 }
 function showNotes(){const n=notes[current];$('#notes-title').textContent=`${String(current+1).padStart(2,'0')}. ${slides[current].dataset.title}`;$('#notes-body').innerHTML=n.paragraphs.map(p=>`<p>${p}</p>`).join('')+`<p class="notes-source">${n.source}</p>`;$('#notes-dialog').showModal();}
 function showToast(message){clearTimeout(toastTimer);$('#status-message').textContent=message;$('#status-message').classList.add('visible');toastTimer=setTimeout(()=>$('#status-message').classList.remove('visible'),3000);}
 async function fullscreen(){try{if(document.fullscreenElement)await document.exitFullscreen();else if(document.documentElement.requestFullscreen)await document.documentElement.requestFullscreen();else showToast('이 브라우저는 전체 화면 전환을 지원하지 않습니다.');}catch{showToast('브라우저의 전체 화면 메뉴를 이용해 주세요.');}}
 $('#next').addEventListener('click',()=>go(current+1));$('#previous').addEventListener('click',()=>go(current-1));
 $('#overview-button').addEventListener('click',overview);$('#notes-button').addEventListener('click',showNotes);$('#fullscreen-button').addEventListener('click',fullscreen);
 document.addEventListener('click',event=>{const close=event.target.closest('[data-close]');if(close){document.getElementById(close.dataset.close).close();return;}const jump=event.target.closest('[data-slide]');if(jump){$('#overview-dialog').close();go(Number(jump.dataset.slide));}});
 for(const dialog of document.querySelectorAll('dialog'))dialog.addEventListener('click',event=>{if(event.target===dialog){const r=dialog.getBoundingClientRect();if(event.clientX<r.left||event.clientX>r.right||event.clientY<r.top||event.clientY>r.bottom)dialog.close();}});
 document.addEventListener('keydown',event=>{
  if(document.querySelector('dialog[open]')||event.ctrlKey||event.metaKey||event.altKey||event.target.closest('input,textarea,select,[contenteditable]'))return;
  if(event.code==='Space'&&event.target.closest('button,a'))return;
  const key=event.key.toLowerCase();
  if(['arrowright','pagedown'].includes(key)||event.code==='Space'){event.preventDefault();go(current+1);}
  else if(['arrowleft','pageup'].includes(key)){event.preventDefault();go(current-1);}
  else if(key==='home'){event.preventDefault();go(0);}else if(key==='end'){event.preventDefault();go(slides.length-1);}
  else if(key==='o'){event.preventDefault();overview();}else if(key==='n'){event.preventDefault();showNotes();}else if(key==='f'){event.preventDefault();fullscreen();}
 });
 let touchStart=null;$('#stage').addEventListener('touchstart',event=>{if(!event.target.closest('button,a'))touchStart={x:event.touches[0].clientX,y:event.touches[0].clientY};},{passive:true});
 $('#stage').addEventListener('touchend',event=>{if(!touchStart)return;const dx=event.changedTouches[0].clientX-touchStart.x,dy=event.changedTouches[0].clientY-touchStart.y;if(Math.abs(dx)>70&&Math.abs(dy)<45)go(current+(dx<0?1:-1));touchStart=null;},{passive:true});
 window.addEventListener('hashchange',()=>go(fromHash(),false));
 document.addEventListener('fullscreenchange',()=>{$('.fullscreen-label').textContent=document.fullscreenElement?'전체 화면 종료':'전체 화면';});
 go(fromHash(),false);
})();
