// Reads scale-app screenshots on the device: a history list, or one detailed reading
(function(){
const base=new URL('.',document.currentScript.src).href;
let worker=null;
const load=()=>new Promise((ok,no)=>{if(window.Tesseract)return ok();const s=document.createElement('script');s.src=base+'tesseract.min.js';s.onload=ok;s.onerror=no;document.head.append(s)});
async function words(file){
  await load();
  if(!worker)worker=await Tesseract.createWorker('eng',1,{workerPath:base+'worker.min.js',corePath:base.replace(/\/$/,''),langPath:base.replace(/\/$/,''),gzip:false});
  // grayscale at no more than 1200px wide reads this app's digits most reliably
  const img=await createImageBitmap(file),k=Math.min(1,1201/img.width),c=document.createElement('canvas');
  c.width=Math.round(img.width*k);c.height=Math.round(img.height*k);
  const g=c.getContext('2d');g.filter='grayscale(1)';g.imageSmoothingQuality='high';g.drawImage(img,0,0,c.width,c.height);
  const{data}=await worker.recognize(c);
  return data;
}
const FIELDS=[['kg',/^weight/],['bmi',/^bmi/],['fat',/^fat/],['muscle',/^muscle/],['visceral',/^visceral/],['bone',/^bone/],['water',/^water/],['bmr',/^bmr\(/],['obesity',/^obesity/],['protein',/^protein/],['lbm',/^lean/],['age',/^bodyage/]];
const dateIn=t=>{const m=t.match(/(\d{2})\s*\/\s*(\d{2})\s*\/\s*(20\d{2})/);return m?m[3]+'-'+m[1]+'-'+m[2]:null};
function parse(data){
  const lines=data.lines.map(l=>({text:l.text.trim(),words:l.words}));
  const rows=[];
  for(const l of lines){
    const date=dateIn(l.text),m=l.text.match(/(\d{1,3}[.,]\d{1,2})\s*[Kk][Gg9]/);
    if(date&&m&&/time/i.test(l.text))rows.push({date,kg:+m[1].replace(',','.')});
  }
  const date=lines.map(l=>dateIn(l.text)).find(Boolean);
  // Detail screen: pair each card label with the number printed under it
  const all=data.words.map(w=>({t:w.text.trim(),x:(w.bbox.x0+w.bbox.x1)/2,y:(w.bbox.y0+w.bbox.y1)/2,x0:w.bbox.x0,x1:w.bbox.x1,h:w.bbox.y1-w.bbox.y0})).filter(w=>w.t);
  const width=Math.max(1,...all.map(w=>w.x1));
  const one={date};
  for(const[key,re]of FIELDS){
    for(const l of lines){
      // join the words of one card column, e.g. "Visceral" "Fat(%)"
      const cols=[];
      for(const w of l.words){const c=cols[cols.length-1];if(c&&w.bbox.x0-c.x1<width*.05){c.t+=w.text;c.x1=w.bbox.x1;c.y1=Math.max(c.y1,w.bbox.y1)}else cols.push({t:w.text,x0:w.bbox.x0,x1:w.bbox.x1,y1:w.bbox.y1})}
      const c=cols.find(c=>re.test(c.t.toLowerCase())&&/[(]|^bmi$|^bodyage$/i.test(c.t));
      if(!c)continue;
      const cx=(c.x0+c.x1)/2;
      const v=all.filter(w=>/^-?\d+([.,]\d+)?$/.test(w.t)&&w.y>c.y1&&w.y<c.y1+width*.12&&Math.abs(w.x-cx)<width*.12).sort((a,b)=>a.y-b.y)[0];
      if(v){one[key]=+v.t.replace(',','.');break}
    }
  }
  // leave out anything outside a believable range rather than save a misread
  const RANGE={bmi:[10,60],fat:[3,60],muscle:[15,80],visceral:[1,30],bone:[1,6],water:[30,80],bmr:[800,3500],obesity:[-50,100],protein:[8,35],lbm:[20,120],age:[10,100]};
  for(const[k,[lo,hi]]of Object.entries(RANGE))if(k in one&&!(one[k]>=lo&&one[k]<=hi))delete one[k];
  if(date&&one.kg&&Object.keys(one).length>3)return[one];
  if(rows.length)return rows;
  return generic(lines.map(l=>l.text),RANGE);
}
// Other apps: any common date style, kg or lb, values written beside or under their labels
const MON='jan feb mar apr may jun jul aug sep oct nov dec'.split(' ');
const pad=n=>String(n).padStart(2,'0');
const today=()=>{const d=new Date();return d.getFullYear()+'-'+pad(d.getMonth()+1)+'-'+pad(d.getDate())};
function anyDate(t){
  let m=t.match(/(20\d\d)[-\/.](\d\d?)[-\/.](\d\d?)/);
  if(m)return m[1]+'-'+pad(m[2])+'-'+pad(m[3]);
  m=t.match(/\b(\d\d?)[-\/. ]([A-Za-z]{3,9})[-\/.,]? ?(20\d\d)/);
  if(m&&MON.includes(m[2].slice(0,3).toLowerCase()))return m[3]+'-'+pad(MON.indexOf(m[2].slice(0,3).toLowerCase())+1)+'-'+pad(m[1]);
  m=t.match(/\b([A-Za-z]{3,9})\.? (\d\d?),? (20\d\d)/);
  if(m&&MON.includes(m[1].slice(0,3).toLowerCase()))return m[3]+'-'+pad(MON.indexOf(m[1].slice(0,3).toLowerCase())+1)+'-'+pad(m[2]);
  m=t.match(/\b(\d\d?)[-\/.](\d\d?)[-\/.](20\d\d)/);
  if(m){
    let d=+m[1],mo=+m[2];
    if(mo>12||(d<=12&&m[3]+'-'+pad(mo)+'-'+pad(d)>today()))[d,mo]=[mo,d];
    return m[3]+'-'+pad(mo)+'-'+pad(d);
  }
  return null;
}
const WEIGHT=/(\d{2,3}(?:[.,]\d{1,2})?)\s*(kgs?|[lI|1]bs?)\b/i;
const toKg=m=>{const v=+m[1].replace(',','.');return /b/i.test(m[2])?Math.round(v*45.359237)/100:v};
const OTHER=[['bmi',/\bbmi\b/i],['fat',/body ?fat(?! ?mass)/i],['muscle',/muscle(?! ?mass)/i],['visceral',/visceral/i],['water',/water/i],['protein',/protein/i],['bone',/bone/i],['lbm',/lean|fat.?free/i],['bmr',/\bbmr\b|basal/i],['age',/(body|metabolic) ?age/i]];
function generic(lines,RANGE){
  const rows=[];
  for(const t of lines){const d=anyDate(t),m=t.match(WEIGHT);if(d&&m)rows.push({date:d,kg:toKg(m)})}
  if(rows.length>1||lines.filter(anyDate).length>1)return rows;
  const one={date:lines.map(anyDate).find(Boolean)||today()};
  const labelled=lines.findIndex(t=>/\bweight\b/i.test(t)&&!/goal|target|ideal/i.test(t));
  let m=null;
  if(labelled>=0)for(const t of lines.slice(labelled,labelled+3))if((m=t.match(WEIGHT)))break;
  if(!m){const all=lines.filter(t=>!/goal|target|ideal|bone|muscle|mass|lean/i.test(t)).map(t=>t.match(WEIGHT)).filter(Boolean);if(all.length===1)m=all[0]}
  if(!m)return rows;
  one.kg=toKg(m);
  for(const[k,re]of OTHER){
    const i=lines.findIndex(t=>re.test(t));
    if(i<0)continue;
    const after=lines[i].slice(lines[i].search(re)).replace(re,'');
    const v=after.match(/^[^\d-]{0,14}(-?\d+(?:[.,]\d+)?)/);
    if(v){const n=+v[1].replace(',','.'),[lo,hi]=RANGE[k];if(n>=lo&&n<=hi)one[k]=n}
  }
  return[one];
}
window.__reader={limits:async()=>({images:true}),json:async(_,o)=>({readings:parse(await words(o.images[0]))})};
})();
