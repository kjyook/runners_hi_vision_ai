
'use strict';
(() => {
const icons = {
 dashboard:'<rect x="3" y="3" width="7" height="7" rx="1.5"/><rect x="14" y="3" width="7" height="7" rx="1.5"/><rect x="3" y="14" width="7" height="7" rx="1.5"/><rect x="14" y="14" width="7" height="7" rx="1.5"/>',
 users:'<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2m20 0v-2a4 4 0 0 0-3-3.87M15 3.13a4 4 0 0 1 0 7.75"/><circle cx="9" cy="7" r="4"/>',
 history:'<path d="M3 11a9 9 0 1 1 2.8 7M3 4v7h7m2-4v5l3 2"/>',
 building:'<rect x="5" y="3" width="14" height="18" rx="2"/><path d="M9 7h1m4 0h1M9 11h1m4 0h1m-5 10v-5h4v5"/>',
 sprout:'<path d="M12 21v-9m0 5C4 18 3 13 3 9c5 0 9 2 9 8Zm0-5c0-6 4-9 9-9 0 5-3 9-9 9Z"/>',
 settings:'<path d="m9 3-.6 2.2-2 .9-2-.6L2 9l1.6 1.6v2.6L2 15l2.4 3.5 2.1-.6 2 .9L9 21h6l.6-2.2 2-.9 2 .6L22 15l-1.6-1.8v-2.6L22 9l-2.4-3.5-2.1.6-2-.9L15 3Z"/><circle cx="12" cy="12" r="3"/>',
 sliders:'<path d="M4 7h6m4 0h6M4 17h10m4 0h2"/><circle cx="12" cy="7" r="2"/><circle cx="16" cy="17" r="2"/>',
 chevron:'<path d="m9 5 7 7-7 7"/>',arrow:'<path d="M4 12h16m-6-6 6 6-6 6"/>',
 calendar:'<rect x="3" y="5" width="18" height="16" rx="2"/><path d="M16 3v4M8 3v4M3 11h18m-13 4h2m4 0h2"/>',
 sparkle:'<path d="m12 3 2.7 6.3L21 12l-6.3 2.7L12 21l-2.7-6.3L3 12l6.3-2.7L12 3Zm7-1v4m-2-2h4"/>',
 check:'<path d="m5 12 4 4L19 6"/>', 'check-circle':'<circle cx="12" cy="12" r="9"/><path d="m8 12 3 3 5-6"/>',
 info:'<circle cx="12" cy="12" r="9"/><path d="M12 11v5m0-9h.01"/>',
 search:'<circle cx="10.5" cy="10.5" r="6.5"/><path d="m16 16 5 5"/>',
 close:'<path d="m6 6 12 12M6 18 18 6"/>',
 orbit:'<ellipse cx="12" cy="12" rx="10" ry="4" transform="rotate(-35 12 12)"/><circle cx="12" cy="12" r="3"/>',
 play:'<path d="m8 4 12 8-12 8Z"/>',pause:'<path d="M8 5v14M16 5v14"/>',
 trend:'<path d="m3 17 6-6 4 4 8-10m-6 0h6v6"/>',phone:'<rect x="7" y="2" width="10" height="20" rx="2"/><path d="M11 18h2"/>',
 moon:'<path d="M21 13a9 9 0 0 1-10-10A9 9 0 1 0 21 13Z"/>',
 clock:'<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>',
 eye:'<path d="M2 12s3-7 10-7 10 7 10 7-3 7-10 7S2 12 2 12Z"/><circle cx="12" cy="12" r="3"/>',
 camera:'<path d="M14 4H10L8 7H4a2 2 0 0 0-2 2v10h20V9a2 2 0 0 0-2-2h-4Z"/><circle cx="12" cy="13" r="4"/>',
 clipboard:'<rect x="5" y="5" width="14" height="16" rx="2"/><rect x="9" y="2" width="6" height="5" rx="1"/><path d="M9 12h6m-6 4h4"/>'
};
const icon = name => `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true">${icons[name] || icons.info}</svg>`;
const hydrateIcons = (root = document) => root.querySelectorAll('[data-icon]').forEach(el => {el.innerHTML = icon(el.dataset.icon); el.removeAttribute('data-icon');});
const $ = sel => document.querySelector(sel);
const escapeHTML = value => String(value).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const storageKey = 'runners-high-prototype-v1';
const defaultState = () => ({maxDay:0,selectedDay:0,time:'09:00',reportTimes:['09:00'],reviews:{},notes:{},count:2160});
let state = defaultState();
try {
 const saved = JSON.parse(localStorage.getItem(storageKey) || 'null');
 if (saved && Number.isInteger(saved.maxDay) && saved.maxDay >= 0 && saved.maxDay <= 2) {
  state = {...state,...saved};
  state.selectedDay = Math.max(0,Math.min(state.maxDay,Number(saved.selectedDay) || 0));
  if (!['08:00','09:00','10:00','14:00','18:00'].includes(state.time)) state.time='09:00';
  if (!Array.isArray(state.reportTimes)) state.reportTimes=Array(state.maxDay+1).fill('09:00');
  state.reportTimes=Array.from({length:state.maxDay+1},(_,i)=>['08:00','09:00','10:00','14:00','18:00'].includes(state.reportTimes[i])?state.reportTimes[i]:'09:00');
  if (!state.reviews || Array.isArray(state.reviews) || typeof state.reviews !== 'object') state.reviews={};
  if (!state.notes || Array.isArray(state.notes) || typeof state.notes !== 'object') state.notes={};
  if (!Number.isFinite(state.count) || state.count < 0) state.count=2160;
 }
} catch {}
let storageAvailable=true;
function save(){try{localStorage.setItem(storageKey,JSON.stringify(state));}catch{storageAvailable=false;}}
let view='briefing', filter='care', rosterFilter='all', query='', rosterQuery='', studentId=null, selectedMetric='phone';
let monitorTimer=null, toastTimer=null, generating=false;
const metrics={phone:{label:'휴대전화',full:'휴대전화 관련 행동',icon:'phone',threshold:20,min:22},head:{label:'엎드림',full:'엎드린 자세',icon:'moon',threshold:22,min:25},away:{label:'자리 비움',full:'자리 비움',icon:'clock',threshold:18,min:18}};
const labels={care:'관리 권고',watch:'관찰 중',stable:'특이 패턴 없음',unknown:'기록 부족'};
const names=['김민준','이서연','박지호','최유진','정하준','한예린','윤서아','김도윤','박수빈','이준서','정지우','최서윤','김지안','이시우','박하윤','한지훈','윤수아','정민서','강예준','임채원','이도현','신유나','송지율','조현우'];
const grades=['고2','고3','고2','고1','고2','고1','고3','고2','고1','고2','고3','고1','고2','고3','고1','고2','고3','고2','고1','고3','고2','고1','고3','고2'];
const avatars=['#eee8d8','#e8e5ee','#e3ece4','#eee4e2','#e6e9d8','#dfe9ec'];
const students=names.map((name,i)=>({id:i+1,name,grade:grades[i],seat:String(i+1).padStart(2,'0'),avatar:avatars[i%avatars.length],phone:Array.from({length:9},(_,j)=>3+(i*3+j*2)%8),head:Array.from({length:9},(_,j)=>4+(i*2+j*3)%9),away:Array.from({length:9},(_,j)=>2+(i+j*2)%7),coverage:[95-i%5,96-i%4,94+i%5]}));
Object.assign(students[0],{phone:[5,7,6,8,17,27,34,31,14]});
Object.assign(students[1],{head:[8,7,10,11,22,30,37,17,10]});
Object.assign(students[2],{away:[4,5,6,8,20,24,28,10,9]});
Object.assign(students[3],{phone:[4,7,8,9,12,15,18,29,32]});
Object.assign(students[4],{head:[5,7,6,9,12,18,17,9,8]});
Object.assign(students[5],{coverage:[42,93,96]});
const mean=arr=>arr.reduce((sum,x)=>sum+x,0)/arr.length;
const dayDate = day => new Date(Date.UTC(2026,9,1+day));
const monthDay = day => `${dayDate(day).getUTCMonth()+1}월 ${dayDate(day).getUTCDate()}일`;
const shortDay = day => `${dayDate(day).getUTCMonth()+1}/${dayDate(day).getUTCDate()}`;
const weekday = day => ['일','월','화','수','목','금','토'][dayDate(day).getUTCDay()];
const fullDate = day => `2026. ${String(dayDate(day).getUTCMonth()+1).padStart(2,'0')}. ${String(dayDate(day).getUTCDate()).padStart(2,'0')}. (${weekday(day)})`;
const reportTime = day => state.reportTimes[day] || '09:00';
function record(student,day=state.selectedDay){
 const values=Object.fromEntries(Object.keys(metrics).map(k=>[k,student[k].slice(day,day+7)]));
 const scores=Object.keys(metrics).map(k=>({key:k,avg:mean(values[k].slice(-3)),last:values[k][6],baseline:mean(values[k].slice(0,4))}));
 const strongest=[...scores].sort((a,b)=>b.avg/metrics[b.key].threshold-a.avg/metrics[a.key].threshold)[0];
 const persistent=scores.find(s=>s.avg>=metrics[s.key].threshold && s.last>=metrics[s.key].min);
 const status=student.coverage[day]<60?'unknown':persistent?'care':scores.some(s=>s.avg>=15||s.last>=17)?'watch':'stable';
 const chosen=persistent||strongest;
 return {...student,status,values,metric:chosen.key,recent:Math.round(chosen.avg),baseline:Math.round(chosen.baseline),latest:chosen.last,coverage:student.coverage[day],validPhotos:Math.round(960*student.coverage[day]/100)};
}
const records = (day=state.selectedDay) => students.map(s=>record(s,day));
const counts = data => Object.fromEntries(Object.keys(labels).map(k=>[k,data.filter(s=>s.status===k).length]));
const reviewKey = (id,day=state.selectedDay) => `${day}:${id}`;
const isReviewed = (id,day=state.selectedDay) => !!state.reviews[reviewKey(id,day)];
function reason(s){
 if(s.status==='unknown') return {title:'관찰 기록이 충분하지 않아요',detail:`유효 관찰 ${s.coverage}% · 카메라 상태 확인`,description:`전날 촬영 예정 기록 중 판단 가능한 사진은 ${s.coverage}%입니다. 학생의 학습 상태를 판단할 근거가 부족해 이번 관리 평가를 보류했어요.`,action:'좌석 카메라의 가림이나 연결 상태를 먼저 확인해 주세요.'};
 if(s.status==='stable') return {title:'뚜렷한 반복 패턴이 없어요',detail:'이번 관찰에서 관리 권고 기준에 해당하지 않음',description:'최근 관찰에서 휴대전화 관련 행동, 엎드린 자세, 자리 비움의 뚜렷한 반복 증가가 확인되지 않았어요. 관찰 결과만으로 실제 집중도나 학습 성과를 판단하지는 않습니다.',action:'평소의 학습 지도와 정기적인 확인을 이어가 주세요.'};
 const title=s.status==='care'?{phone:'휴대전화 관련 관찰 증가',head:'엎드린 자세 반복 관찰',away:'자리 비움 반복 관찰'}[s.metric]:`${metrics[s.metric].label} 추이 확인 필요`;
 const trend=s.latest<s.values[s.metric][5]?'최근 관찰 비율은 줄었지만, 며칠간의 패턴을 조금 더 살펴볼 필요가 있어요.':s.status==='watch'?'일시적인 변화인지, 이어지는 패턴인지 다음 브리핑에서 함께 살펴볼게요.':'반복되는 변화가 있어 선생님의 확인을 권합니다.';
 const action={phone:'학습용 기기 사용 여부와 최근 학습 상황을 짧게 확인해 주세요.',head:'최근 컨디션과 휴식 계획을 확인하고 학습 일정을 함께 점검해 주세요.',away:'수업 이동이나 상담 등 예정된 자리 비움이었는지 확인해 주세요.'}[s.metric];
 return {title,detail:`최근 3일 평균 ${s.recent}% · 이전 4일 ${s.baseline}%`,description:`최근 3일간 유효 사진 중 ${metrics[s.metric].full}이 관찰된 비율은 평균 ${s.recent}%로, 이전 4일 평균 ${s.baseline}%와 차이가 있어요. ${trend}`,action};
}
function badge(s,day=state.selectedDay){return `<span class="badge ${s.status}">${labels[s.status]}</span>${isReviewed(s.id,day)?'<span class="badge done">확인 완료</span>':''}`;}
function spark(s){
 if(s.status==='unknown')return '<div class="spark-wrap"><div class="spark-label" style="text-align:center">기록 부족<br>—</div></div>';
 const v=s.values[s.metric],points=v.map((n,i)=>`${3+i*11.5},${28-n/50*25}`).join(' '),color=s.status==='care'?'#b79160':s.status==='watch'?'#a9a06d':'#9ab089';
 return `<div class="spark-wrap"><svg viewBox="0 0 75 32" role="img" aria-label="${metrics[s.metric].label} 최근 7일 관찰 비율: ${v.join(', ')}퍼센트"><path d="M0 29H75" stroke="#edf0e7"/><polyline points="${points}" fill="none" stroke="${color}" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round"/><circle cx="72" cy="${28-v[6]/50*25}" r="2.3" fill="${color}"/></svg><div class="spark-label">${s.status==='unknown'?'자료 부족':s.latest+'% 관찰'}</div></div>`;
}
function profile(s){return `<div class="student-profile"><span class="student-avatar" style="background:${s.avatar}">${s.name.slice(1,2)}</span><div><strong>${s.name}</strong><small>${s.grade} · ${s.seat}번 좌석</small></div></div>`;}
function renderFilters(id,active,data,includeStable=false){
 const count=counts(data),items=includeStable?[['all','전체',24],['care','관리 권고',count.care],['watch','관찰 중',count.watch],['unknown','기록 부족',count.unknown]]:[['care','관리 권고',count.care],['watch','관찰 중',count.watch],['all','전체',24]];
 $(id).innerHTML=items.map(([k,label,n])=>`<button class="filter ${active===k?'active':''}" data-filter="${k}" data-target="${includeStable?'roster':'briefing'}" aria-pressed="${active===k}">${label}<span>${n}</span></button>`).join('');
}
function filtered(data,current,search){const rank={care:0,watch:1,unknown:2,stable:3};return data.filter(s=>(current==='all'||s.status===current)&&(!search||s.name.includes(search)||s.seat.includes(search))).sort((a,b)=>rank[a.status]-rank[b.status]||a.id-b.id);}
function renderStudentList(){
 const data=records(),list=filtered(data,filter,query);
 $('#student-list').innerHTML=list.length?list.map(s=>{const why=reason(s);return `<article class="student-row"><div class="student-profile"><span class="student-avatar" style="background:${s.avatar}">${s.name.slice(1,2)}</span><div><button class="student-name-button" data-student="${s.id}" aria-label="${s.name} 상세 보기"><strong>${s.name}</strong></button><small>${s.grade} · ${s.seat}번 좌석</small></div></div><div class="reason-cell"><div class="reason-title">${why.title}${isReviewed(s.id)?'<span class="badge done">확인 완료</span>':filter==='all'?`<span class="badge ${s.status}">${labels[s.status]}</span>`:''}</div><div class="reason-detail">${why.detail}</div></div>${spark(s)}<button class="icon-button row-arrow" data-student="${s.id}" aria-label="${s.name} 관찰 근거 보기">${icon('chevron')}</button></article>`;}).join(''):`<div class="empty">${icon('search')}${query?'검색 결과가 없어요. 이름이나 좌석 번호를 확인해 주세요.':'이 상태에 해당하는 학생이 없어요.'}</div>`;
 const care=data.filter(s=>s.status==='care'),done=care.filter(s=>isReviewed(s.id)).length;
 $('#review-count').textContent=`${done} / ${care.length}명 확인`;
}
function renderStats(data){const c=counts(data);const items=[['care','확인할 학생','clipboard','반복되는 변화가 관찰됐어요'],['watch','관찰 중인 학생','eye','다음 브리핑에서 추이를 살펴봐요'],['stable','특이 패턴 없음','check-circle','관찰된 행동에 뚜렷한 변화가 없어요'],['unknown','관찰 기록 부족','camera','평가에 필요한 기록을 확인해요']];$('#stats').innerHTML=items.map(([key,label,i,sub])=>`<button class="stat ${filter===key?'selected':''}" data-stat="${key}" aria-label="${label} ${c[key]}명 보기" aria-pressed="${filter===key}"><div class="stat-title">${label}${icon(i)}</div><div class="stat-value mono">${c[key]}<span>명</span></div><div class="stat-sub">${sub}</div></button>`).join('');}
function renderInsights(data){
 const c=counts(data),day=state.selectedDay;
 const improved=day?data.filter(s=>record(students[s.id-1],day-1).status==='care'&&s.status!=='care').length:0;
 const items=[{icon:'trend',color:'orange',title:`${c.care}명에게 먼저 관심을 전해 주세요`,desc:'여러 날 반복된 관찰 패턴을 바탕으로<br>오늘 확인할 학생을 정리했어요.'},{icon:improved?'sprout':'eye',color:'green',title:improved?`${improved}명은 관찰 비율이 줄었어요`:`${c.watch}명은 변화 추이를 살펴봐요`,desc:improved?'이전 관리 권고 대상의 변화예요.<br>며칠 더 이어지는지 함께 살펴봐요.':'일시적인 변화인지 확인할 수 있도록<br>다음 브리핑에서도 이어서 관찰해요.'},{icon:c.unknown?'camera':'check-circle',color:'',title:c.unknown?`${c.unknown}명의 관찰 기록이 부족해요`:'모든 좌석의 관찰 기록이 준비됐어요',desc:c.unknown?'가려지거나 누락된 사진이 있어요.<br>카메라 상태를 먼저 확인해 주세요.':'전날의 유효 관찰 기록을 바탕으로<br>학생별 패턴을 비교했어요.'}];
 $('#insight-list').innerHTML=items.map(i=>`<div class="insight-item"><div class="insight-symbol ${i.color}">${icon(i.icon)}</div><div><strong>${i.title}</strong><p>${i.desc}</p></div></div>`).join('');
}
function renderBriefing(){
 const data=records(),c=counts(data),day=state.selectedDay;
 $('#hero-tag').textContent=`DAILY CARE BRIEFING · ${reportTime(day)}`;
 $('#hero-title').innerHTML=c.care?`오늘은 <em>${c.care}명의 학생</em>을<br>먼저 살펴봐 주세요.`:'오늘은 <em>추가 관리 권고</em>가<br>없는 날이에요.';
 $('#hero-description').textContent=`${monthDay(day-1)} 학습 기록과 최근 7일의 변화를 모아 정리했어요.`;
 $('#hero-period').textContent=`관찰 기간 ${shortDay(day-7)}–${shortDay(day-1)}`;
 $('#seat-matrix').innerHTML=data.map(s=>`<span class="seat-dot ${s.status}"></span>`).join('');
 renderStats(data);renderFilters('#briefing-filters',filter,data);renderStudentList();renderInsights(data);
 $('#next-report-label').textContent=`다음 브리핑 ${monthDay(state.maxDay+1)} ${state.time}`;
 $('#flow-time').textContent=`매일 ${state.time}`;
 $('#generate-button').disabled=state.maxDay>=2||generating;
 $('#generate-button').innerHTML=state.maxDay>=2?`${icon('check-circle')}<span>3일간의 체험을 완료했어요</span>`:`${icon('sparkle')}<span>다음 날 브리핑 만들기</span>${icon('arrow')}`;
 $('#demo-day-label').textContent=`3일간의 변화를 체험해 보세요 · ${state.maxDay+1} / 3일`;
 updateMonitorUI();
}
function renderRoster(){const data=records();renderFilters('#roster-filters',rosterFilter,data,true);const list=filtered(data,rosterFilter,rosterQuery);$('#roster-grid').innerHTML=list.length?list.map(s=>`<button class="roster-card" data-student="${s.id}" aria-label="${s.name} ${labels[s.status]} 상세 보기"><div class="roster-card-top">${profile(s)}<span class="badge ${s.status}">${labels[s.status]}</span></div><p class="reason-detail">${reason(s).title}</p><div class="roster-bottom"><span>유효 관찰 ${s.coverage}%</span><span>${isReviewed(s.id)?'선생님 확인 완료':'관찰 근거 보기'} ↗</span></div></button>`).join(''):`<div class="empty">${icon('search')}검색 결과가 없어요.</div>`;}
function renderHistory(){$('#history-list').innerHTML=Array.from({length:state.maxDay+1},(_,i)=>state.maxDay-i).map(day=>{const data=records(day),c=counts(data),done=data.filter(s=>s.status==='care'&&isReviewed(s.id,day)).length;return `<article class="history-card"><div class="history-date"><small>2026. ${dayDate(day).getUTCMonth()+1}</small><strong>${String(dayDate(day).getUTCDate()).padStart(2,'0')}</strong><small>${weekday(day)}요일</small></div><div class="history-content"><h2>${monthDay(day)} 관리 브리핑</h2><p>${reportTime(day)} 생성 · ${monthDay(day-1)} 관찰 기록 기준 · 24명</p><div class="badges"><span class="badge care">관리 권고 ${c.care}명</span><span class="badge watch">관찰 중 ${c.watch}명</span><span class="badge done">${done}명 확인 완료</span></div></div><button class="button" data-history="${day}">브리핑 보기 ${icon('arrow')}</button></article>`;}).join('');}
function render(){
 const latest=counts(records(state.maxDay));$('#nav-count').textContent=latest.care;
 $('#report-date').innerHTML=Array.from({length:state.maxDay+1},(_,i)=>state.maxDay-i).map(day=>`<option value="${day}" ${day===state.selectedDay?'selected':''}>${fullDate(day)}</option>`).join('');
 const titles={briefing:['A LITTLE ATTENTION, A BIG DIFFERENCE',state.selectedDay===state.maxDay?'오늘의 관리 브리핑':`${monthDay(state.selectedDay)} 관리 브리핑`,'하루의 관찰을 모아, 필요한 관심을 전할 시간이에요.'],students:['EVERY STUDENT, EVERY SMALL CHANGE','학생 현황','학생 24명의 최근 관찰과 선생님의 확인 기록을 살펴보세요.'],history:['SMALL STEPS, LASTING CHANGE','브리핑 기록','매일의 관찰과 관리 권고를 이어서 살펴보세요.']};
 $('#page-eyebrow').textContent=titles[view][0];$('#page-title').textContent=titles[view][1];$('#page-subtitle').textContent=titles[view][2];$('#breadcrumb-current').textContent=titles[view][1];
 for(const v of ['briefing','students','history']){$(`#${v}-view`).hidden=view!==v;}
 document.querySelectorAll('.nav-item[data-nav]').forEach(b=>{b.classList.toggle('active',b.dataset.nav===view);if(b.dataset.nav===view)b.setAttribute('aria-current','page');else b.removeAttribute('aria-current');});
 $('.date-control').hidden=view==='history';
 if(view==='briefing')renderBriefing();if(view==='students')renderRoster();if(view==='history')renderHistory();
 hydrateIcons();
}
function navigate(next){view=next;render();window.scrollTo({top:0,behavior:'auto'});}
function toast(message){clearTimeout(toastTimer);$('#toast-text').textContent=message;$('#toast').classList.add('show');toastTimer=setTimeout(()=>$('#toast').classList.remove('show'),3600);}
function scene(type,index){
 const poses={phone:'<path d="M98 60c-9 1-17 13-18 34h41c0-20-8-32-16-34" fill="#a0b398"/><circle cx="102" cy="45" r="15" fill="#c4b99d"/><path d="M88 41c1-17 26-19 29-1l-6 1-3-6-12 5" fill="#707767"/><path d="m88 73 20 13 15-16" stroke="#c4b99d" stroke-width="8" fill="none" stroke-linecap="round"/><rect x="119" y="59" width="10" height="18" rx="2" fill="#5d6c5a" transform="rotate(15 119 59)"/>',head:'<path d="M75 91c1-22 9-33 27-34l30 27v11" fill="#99ad90"/><path d="M89 89h45" stroke="#c2b698" stroke-width="9" stroke-linecap="round"/><ellipse cx="124" cy="76" rx="16" ry="14" fill="#c5b99a"/><path d="M110 76c-4-20 23-22 28-5l-3 8-8-8-14 9" fill="#737a65"/>',away:'<path d="M90 103V67q0-5 5-5h28q5 0 5 5v36" fill="#c7d0be"/><path d="M97 101v30m24-30v30" stroke="#9dab90" stroke-width="4"/>',study:'<path d="M87 96c0-22 5-34 17-34s22 13 22 34" fill="#a1b394"/><circle cx="104" cy="47" r="14" fill="#c4b99d"/><path d="M90 44c-1-18 27-19 28-1l-5-1-2-8-12 8" fill="#717a65"/><path d="m96 76 20 17 18 1" stroke="#c4b99d" stroke-width="7" fill="none" stroke-linecap="round"/>'};
 return `<svg viewBox="0 0 220 145" aria-hidden="true"><rect width="220" height="145" fill="${index%2?'#e9ede2':'#eef0e7'}"/><path d="M0 114H220v31H0Z" fill="#dee5d5"/><path d="M14 15h60v44H14Z" fill="#dce4d2"/><path d="M44 15v44M14 37h60" stroke="#f3f5ee" stroke-width="3"/><path d="M186 45v45" stroke="#9eb08d" stroke-width="2"/><path d="M186 67c-13-1-15-11-13-17 10 2 16 8 13 17m0-6c11-2 16-9 13-16-10 2-13 8-13 16" fill="#b0c29c"/><path d="M176 83h20l-4 16h-12Z" fill="#c8ceb8"/>${poses[type]||poses.study}<path d="M57 99h110v7H57Z" fill="#bcc8aa"/><path d="M65 106v39m94-39v39" stroke="#a5b495" stroke-width="5"/><path d="m124 89 24-1 8 9-27 1Z" fill="#fafbf5"/><path d="m130 91 13-1m-11 4 15-1" stroke="#c8d2bb" stroke-width="1"/><path d="M56 97h29v2H56Z" fill="#b1bea0"/></svg>`;
}
function renderDetailChart(){
 const s=record(students[studentId-1]),values=s.values[selectedMetric];
 $('#metric-tabs').innerHTML=Object.keys(metrics).map(k=>`<button class="metric-tab ${k===selectedMetric?'active':''}" data-metric="${k}" aria-pressed="${k===selectedMetric}">${metrics[k].label}</button>`).join('');
 $('#detail-chart').innerHTML=`<div class="chart-y" aria-hidden="true"><span>50%</span><span>25%</span><span>0%</span></div><div class="chart-columns" role="img" aria-label="${metrics[selectedMetric].label} 관찰 비율. ${values.map((v,i)=>shortDay(state.selectedDay-7+i)+' '+v+'퍼센트').join(', ')}">${values.map((n,i)=>`<div class="chart-col"><div class="chart-bar" style="height:${n/50*100}%"><span class="chart-value">${n}%</span></div><span class="chart-label">${shortDay(state.selectedDay-7+i)}</span></div>`).join('')}</div>`;
}
function openStudent(id){
 studentId=id;const s=record(students[id-1]),why=reason(s);selectedMetric=s.metric;
 const missing=s.status==='unknown';
 $('#detail-content').innerHTML=`<div class="dialog-head"><div class="student-profile"><span class="student-avatar" style="background:${s.avatar}">${s.name.slice(1,2)}</span><div><strong id="detail-name">${s.name}</strong><small>${s.grade} · ${s.seat}번 좌석 · ${monthDay(state.selectedDay)} 브리핑</small></div></div><div class="detail-head-actions"><span class="badge ${s.status}">${labels[s.status]}</span><button class="icon-button" data-close="detail-dialog" aria-label="학생 상세 닫기">${icon('close')}</button></div></div><div class="dialog-body"><section class="recommendation"><h3>${icon(missing?'camera':s.status==='stable'?'check-circle':'sparkle')}${why.title}</h3><p>${why.description}</p><div class="action-line">${icon('arrow')}<span>${why.action}</span></div></section>${missing?`<div class="chart-panel"><h3 style="font-size:13px">관찰 기록 확인이 필요해요</h3><p style="font-size:12px;color:var(--muted);margin-top:10px">예정된 960장 중 ${s.validPhotos}장만 판단 가능한 상태입니다. 충분한 관찰이 확보되기 전에는 행동 추이나 관리 필요도를 표시하지 않아요.</p><div class="chart-caption">${icon('info')}데모 상황: 좌석 카메라 일부 가림</div></div>`:`<section class="chart-panel"><div class="chart-heading"><div><h3>최근 7일의 관찰 패턴</h3><p>${shortDay(state.selectedDay-7)}–${shortDay(state.selectedDay-1)} · 유효 사진 대비 관찰 비율</p></div><div class="metric-tabs" id="metric-tabs" aria-label="관찰 행동 선택"></div></div><div class="detail-chart" id="detail-chart"></div><div class="chart-caption">${icon('info')}사진에 보인 행동의 비율이며, 실제 행동 시간이나 집중도를 의미하지 않아요.</div></section><div class="evidence-heading"><h3>${monthDay(state.selectedDay-1)} 관찰 장면 예시</h3><small>실제 사진을 대신한 설명용 일러스트</small></div><div class="evidence-grid">${['13:20','14:10','15:40'].map((time,i)=>`<div class="evidence"><div class="scene">${scene(s.status==='stable'?'study':s.metric,i)}<span class="scene-time">${time}</span><span class="scene-label">SAMPLE</span></div><p>${s.status==='stable'?'책상 앞에 앉은 모습':metrics[s.metric].full+' 관찰'}</p></div>`).join('')}</div>`}<div class="teacher-note"><label for="teacher-note">선생님 확인 메모</label><textarea id="teacher-note" maxlength="800" placeholder="학생과 확인한 내용이나 다음에 살펴볼 점을 남겨 주세요.">${escapeHTML(state.notes[reviewKey(id)]||'')}</textarea><div class="note-meta">이 브리핑의 기록으로 저장됩니다. · 최대 800자</div></div></div><div class="dialog-footer"><small id="detail-saved-status">${isReviewed(id)?'선생님이 확인한 브리핑입니다.':'학생의 상황은 선생님의 확인으로 완성돼요.'}</small><div class="dialog-footer-actions"><button class="button" id="save-note">메모 저장</button><button class="button primary" id="mark-reviewed">${icon(isReviewed(id)?'history':'check')}<span>${isReviewed(id)?'확인 취소':'확인 완료'}</span></button></div></div>`;
 if(!missing)renderDetailChart();
 if(!$('#detail-dialog').open)$('#detail-dialog').showModal();
}
function persistNote(){state.notes[reviewKey(studentId)]=$('#teacher-note').value.trim();save();}
function updateMonitorUI(){
 $('#observation-count').textContent=state.count.toLocaleString('ko-KR');
 $('#monitor-title').classList.toggle('playing',!!monitorTimer);
 $('#monitor-toggle').innerHTML=monitorTimer?`${icon('pause')}<span>관찰 데모 일시정지</span>`:`${icon('play')}<span>관찰 데모 재생</span>`;
 $('#global-monitor-status').textContent=monitorTimer?'모의 관찰 기록 누적 중':'관찰 데모 준비됨';
 $('#monitor-explainer').textContent=monitorTimer?'모의 사진이 3초마다 24장씩 쌓이고 있어요. 현재 브리핑의 관리 권고는 그대로 유지됩니다.':'관찰 기록이 늘어나도 관리 권고는 다음 브리핑 시간에 한 번만 갱신돼요.';
 $('#monitor-bars').innerHTML=Array.from({length:46},(_,i)=>`<span style="height:${9+(i*7+Math.floor(state.count/24)*3)%18}px"></span>`).join('');
}
function stopMonitor(){if(monitorTimer){clearInterval(monitorTimer);monitorTimer=null;save();updateMonitorUI();}}
function toggleMonitor(){if(monitorTimer){stopMonitor();toast('관찰 데모를 일시정지했어요.');}else{monitorTimer=setInterval(()=>{state.count+=24;updateMonitorUI();},3000);updateMonitorUI();toast('관찰 누적을 시작했어요. 브리핑은 다음 생성 시점에 갱신돼요.');}}
async function generateReport(){
 if(generating||state.maxDay>=2)return;
 generating=true;stopMonitor();$('#generate-button').disabled=true;
 const dialog=$('#generation-dialog');$('#generation-progress').style.width='0%';
 const steps=[...document.querySelectorAll('.generation-step')];steps.forEach(s=>s.classList.remove('active','complete'));
 dialog.showModal();
 for(let i=0;i<3;i++){steps.forEach((s,j)=>{s.classList.toggle('active',j===i);s.classList.toggle('complete',j<i);});$('#generation-progress').style.width=`${(i+1)*33.333}%`;await new Promise(r=>setTimeout(r,750));}
 state.maxDay+=1;state.selectedDay=state.maxDay;state.reportTimes[state.maxDay]=state.time;state.count=2160;
 generating=false;save();dialog.close();filter='care';query='';$('#briefing-search').value='';view='briefing';render();window.scrollTo({top:0,behavior:'auto'});
 toast(`${monthDay(state.maxDay)} 브리핑이 준비됐어요. 관리 권고 ${counts(records()).care}명을 확인해 주세요.`);
}
function openSettings(){$('#report-time').value=state.time;$('#settings-dialog').showModal();}
document.addEventListener('click',event=>{
 const button=event.target.closest('button');if(!button)return;
 if(button.dataset.nav){navigate(button.dataset.nav);return;}
 if(button.dataset.student){openStudent(Number(button.dataset.student));return;}
 if(button.dataset.close){document.getElementById(button.dataset.close).close();return;}
 if(button.dataset.action==='settings'){openSettings();return;}
 if(button.dataset.filter){if(button.dataset.target==='roster'){rosterFilter=button.dataset.filter;renderRoster();}else{filter=button.dataset.filter;renderBriefing();}return;}
 if(button.dataset.stat){filter=button.dataset.stat;renderBriefing();$('#priority-heading').scrollIntoView({block:'nearest',behavior:'smooth'});return;}
 if(button.dataset.metric){selectedMetric=button.dataset.metric;renderDetailChart();return;}
 if(button.dataset.history!==undefined){state.selectedDay=Number(button.dataset.history);save();filter='care';query='';$('#briefing-search').value='';navigate('briefing');return;}
 if(button.id==='save-note'){persistNote();$('#detail-saved-status').textContent=storageAvailable?'메모가 저장됐어요.':'현재 화면에 메모를 보관했어요.';toast(storageAvailable?'선생님 메모를 저장했어요.':'브라우저 저장이 제한되어 현재 화면에만 보관했어요.');return;}
 if(button.id==='mark-reviewed'){persistNote();const key=reviewKey(studentId);state.reviews[key]=!state.reviews[key];save();const reviewed=state.reviews[key];$('#detail-dialog').close();render();toast(reviewed?'확인 완료로 기록했어요. 다음 브리핑에서도 변화를 살펴볼게요.':'확인 완료 표시를 취소했어요.');return;}
 if(button.id==='monitor-toggle'){toggleMonitor();return;}
 if(button.id==='generate-button'){generateReport();return;}
 if(button.id==='reset-demo'){stopMonitor();state=defaultState();save();view='briefing';filter='care';rosterFilter='all';query='';rosterQuery='';$('#briefing-search').value='';$('#roster-search').value='';render();window.scrollTo({top:0,behavior:'auto'});toast('첫날 브리핑으로 돌아왔어요. 데모 기록을 초기화했습니다.');}
});
$('#briefing-search').addEventListener('input',event=>{query=event.target.value.trim();renderStudentList();});
$('#roster-search').addEventListener('input',event=>{rosterQuery=event.target.value.trim();renderRoster();});
$('#report-date').addEventListener('change',event=>{state.selectedDay=Number(event.target.value);save();filter='care';query='';$('#briefing-search').value='';render();});
$('#settings-form').addEventListener('submit',event=>{event.preventDefault();state.time=$('#report-time').value;save();$('#settings-dialog').close();render();toast(`다음 브리핑 시간을 매일 ${state.time}로 저장했어요.`);});
$('#generation-dialog').addEventListener('cancel',event=>event.preventDefault());
for(const id of ['detail-dialog','settings-dialog']){const dialog=document.getElementById(id);dialog.addEventListener('click',event=>{if(event.target===dialog){const r=dialog.getBoundingClientRect();if(event.clientX<r.left||event.clientX>r.right||event.clientY<r.top||event.clientY>r.bottom)dialog.close();}});}
window.addEventListener('pagehide',save);
hydrateIcons();render();
})();

