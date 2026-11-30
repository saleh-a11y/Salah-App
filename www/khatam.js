/* Qur'ān reading: the pages read each day and the khatam plan.
   Shared by the main app (index.html) and the reader (quran.html); both use the same storage.
   q_rd  = pages read today {d:'YYYY-MM-DD', s:[pages]}
   q_kh  = the khatam plan  {s:start page, d0:start day, e:finish-by day, n:next page to read, lg:{day:pages}, fin:day finished}
   q_khd = khatams finished [{s:start day, e:finish day}]
   q_rm  = daily reminder: '' (off), 'f' (after Fajr), 'e' (after Esha) */
(function(){
const N=847;
const SUR=["Al-Fātiḥah","Al-Baqarah","Āl ʿImrān","An-Nisāʾ","Al-Māʾidah","Al-Anʿām","Al-Aʿrāf","Al-Anfāl","At-Tawbah","Yūnus","Hūd","Yūsuf","Ar-Raʿd","Ibrāhīm","Al-Ḥijr","An-Naḥl","Al-Isrāʾ","Al-Kahf","Maryam","Ṭā Hā","Al-Anbiyāʾ","Al-Ḥajj","Al-Muʾminūn","An-Nūr","Al-Furqān","Ash-Shuʿarāʾ","An-Naml","Al-Qaṣaṣ","Al-ʿAnkabūt","Ar-Rūm","Luqmān","As-Sajdah","Al-Aḥzāb","Sabaʾ","Fāṭir","Yā Sīn","Aṣ-Ṣāffāt","Ṣād","Az-Zumar","Ghāfir","Fuṣṣilat","Ash-Shūrā","Az-Zukhruf","Ad-Dukhān","Al-Jāthiyah","Al-Aḥqāf","Muḥammad","Al-Fatḥ","Al-Ḥujurāt","Qāf","Adh-Dhāriyāt","Aṭ-Ṭūr","An-Najm","Al-Qamar","Ar-Raḥmān","Al-Wāqiʿah","Al-Ḥadīd","Al-Mujādilah","Al-Ḥashr","Al-Mumtaḥanah","Aṣ-Ṣaff","Al-Jumuʿah","Al-Munāfiqūn","At-Taghābun","Aṭ-Ṭalāq","At-Taḥrīm","Al-Mulk","Al-Qalam","Al-Ḥāqqah","Al-Maʿārij","Nūḥ","Al-Jinn","Al-Muzzammil","Al-Muddaththir","Al-Qiyāmah","Al-Insān","Al-Mursalāt","An-Nabaʾ","An-Nāziʿāt","ʿAbasa","At-Takwīr","Al-Infiṭār","Al-Muṭaffifīn","Al-Inshiqāq","Al-Burūj","Aṭ-Ṭāriq","Al-Aʿlā","Al-Ghāshiyah","Al-Fajr","Al-Balad","Ash-Shams","Al-Layl","Aḍ-Ḍuḥā","Ash-Sharḥ","At-Tīn","Al-ʿAlaq","Al-Qadr","Al-Bayyinah","Az-Zalzalah","Al-ʿĀdiyāt","Al-Qāriʿah","At-Takāthur","Al-ʿAṣr","Al-Humazah","Al-Fīl","Quraysh","Al-Māʿūn","Al-Kawthar","Al-Kāfirūn","An-Naṣr","Al-Masad","Al-Ikhlāṣ","Al-Falaq","An-Nās"];
const two=n=>String(n).padStart(2,'0');
const ymd=d=>d.getFullYear()+'-'+two(d.getMonth()+1)+'-'+two(d.getDate());
const day=s=>{const a=String(s).split('-').map(Number);return new Date(a[0],a[1]-1,a[2])};
const today=()=>ymd(new Date());
const gap=(a,b)=>Math.round((day(b)-day(a))/864e5); // whole days from a to b
const get=(k,f)=>{try{const v=JSON.parse(localStorage.getItem(k));return v==null?f:v}catch(e){return f}};
const put=(k,v)=>{try{localStorage.setItem(k,JSON.stringify(v))}catch(e){}};
const okDay=s=>/^\d{4}-\d{2}-\d{2}$/.test(s||'');
const clamp=p=>Math.min(N,Math.max(1,Math.round(+p)||1));

function raw(){const k=get('q_kh',null);return k&&typeof k==='object'&&okDay(k.e)&&k.n>=1?k:null}
function plan(){const k=raw();return k&&!k.fin?k:null}              // the khatam being read now
function finishedToday(){const k=raw();return !!(k&&k.fin===today())}
function rd(){const r=get('q_rd',null),t=today();return r&&r.d===t&&Array.isArray(r.s)?r:{d:t,s:[]}}
function trim(o,n){const ks=Object.keys(o).sort();while(ks.length>n)delete o[ks.shift()]}

function status(){ // today's share of the plan
  const k=plan();if(!k)return null;
  const t=today(),done=(k.lg&&k.lg[t])||0,left=N+1-k.n,daysLeft=Math.max(1,gap(t,k.e)+1);
  const target=Math.max(1,Math.ceil((left+done)/daysLeft));
  return{k,done,target,left,daysLeft,next:Math.min(N,k.n),pct:Math.floor((k.n-1)/N*100),late:gap(t,k.e)<0,pp:k.pp||target};
}
function read(p){ // the reader: page p was read (the reader turned on past it, or stayed on the last page)
  p=clamp(p);const r=rd();if(!r.s.includes(p)){r.s.push(p);put('q_rd',r)}
  const k=plan();if(!k||p!==k.n)return null;
  const t=today();k.lg=k.lg||{};k.lg[t]=(k.lg[t]||0)+1;trim(k.lg,90);k.n=p+1;
  if(k.n>N){k.fin=t;put('q_kh',k);const h=get('q_khd',[]);h.push({s:k.d0,e:t});put('q_khd',h.slice(-100));return'done'}
  put('q_kh',k);const st=status();return st&&st.done===st.target?'goal':'ok';
}
function start(from,end){ // a new plan, or a new finish date for the current one
  const old=plan(),t=today();from=clamp(from);if(!okDay(end)||gap(t,end)<0)end=t;
  const keep=old&&old.n===from,days=gap(t,end)+1;
  const k={s:keep?old.s:from,d0:keep?old.d0:t,e:end,n:from,lg:keep&&old.lg?old.lg:{},pp:Math.max(1,Math.ceil((N+1-from)/days))};
  put('q_kh',k);return k;
}
function setPage(p){ // "I'm on page …": moves the khatam (counts the pages skipped forward as read today)
  const k=plan();if(!k)return null;p=clamp(p);const t=today(),d=p-k.n;k.lg=k.lg||{};
  if(d>0)k.lg[t]=(k.lg[t]||0)+d;else if(d<0&&k.lg[t])k.lg[t]=Math.max(0,k.lg[t]+d);
  k.n=p;put('q_kh',k);return k;
}
function stop(){try{localStorage.removeItem('q_kh')}catch(e){}}
function endFor(from,perDay){return ymd(new Date(Date.now()+Math.max(0,Math.ceil((N+1-clamp(from))/Math.max(1,perDay))-1)*864e5))}
function perDayFor(from,end){return Math.max(1,Math.ceil((N+1-clamp(from))/Math.max(1,gap(today(),end)+1)))}
function lastPage(){let n=1;try{n=clamp(localStorage.getItem('q_page')||1)}catch(e){}return n}
function continuePage(){const k=plan();return k?Math.min(N,k.n):lastPage()}
function reminder(){const v=get('q_rm','');return v==='f'||v==='e'?v:''}
function setReminder(v){put('q_rm',v==='f'||v==='e'?v:'')}
function history(){const h=get('q_khd',[]);return Array.isArray(h)?h:[]}
function dump(){return{page:lastPage(),bm:get('q_bm',[]),kh:raw(),khd:history(),rm:reminder()}} // for the backup
function load(o){ // from a backup
  if(!o||typeof o!=='object')return;
  if(o.page)try{localStorage.setItem('q_page',String(clamp(o.page)))}catch(e){}
  if(Array.isArray(o.bm))put('q_bm',o.bm.filter(b=>b&&b.p>=1&&b.p<=N).slice(0,500));
  const k=o.kh;if(k&&typeof k==='object'&&okDay(k.e)&&k.n>=1&&k.n<=N+1)put('q_kh',{s:clamp(k.s),d0:okDay(k.d0)?k.d0:today(),e:k.e,n:Math.round(k.n),lg:k.lg&&typeof k.lg==='object'?k.lg:{},pp:+k.pp||0,fin:okDay(k.fin)?k.fin:undefined});
  if(Array.isArray(o.khd))put('q_khd',o.khd.filter(x=>x&&okDay(x.e)).slice(-100));
  setReminder(o.rm);
}
window.KH={N,SUR,ymd,day,today,gap,plan,status,read,start,setPage,stop,endFor,perDayFor,lastPage,continuePage,finishedToday,readToday:()=>rd().s.length,reminder,setReminder,history,dump,load};
})();
