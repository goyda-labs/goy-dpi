'use strict';
const $ = (id) => document.getElementById(id),
  all = (s) => Array.from(document.querySelectorAll(s));
let activeContent = $('content');
const token = document.querySelector('[name=token]').value,
  modal = $('modal'),
  content = $('content');
let state,
  timer,
  busy = false,
  latest = '',
  checking = false,
  refreshOnClose = false;
async function api(op, args = {}) {
  const r = await fetch('api', {
    method: 'POST',
    headers: { 'X-GoyDPI': token, 'Content-Type': 'application/json' },
    body: JSON.stringify({ op, ...args }),
  });
  if (!r.ok) throw Error((await r.text()).trim());
  return r.json();
}
function note(msg) {
  if (modal.open) {
    $('message').textContent = msg;
    return;
  }
  clearTimeout(timer);
  $('toast').hidden = false;
  $('toast').textContent = msg;
  timer = setTimeout(() => ($('toast').hidden = true), 5000);
}
function run(fn) {
  return async (e) => {
    try {
      await fn(e);
    } catch (err) {
      note(err.message);
    }
  };
}
function add(parent, tag, text = '', cls = '') {
  const e = document.createElement(tag);
  e.className = cls;
  e.textContent = text;
  parent.append(e);
  return e;
}
function button(label, fn, primary = false, parent = $('buttons')) {
  const b = add(parent, 'button', label, primary ? 'primary' : '');
  b.type = 'button';
  b.onclick = run(async () => {
    b.disabled = true;
    try {
      await fn();
    } finally {
      b.disabled = false;
    }
  });
  return b;
}
function options(sel, items) {
  sel.replaceChildren();
  for (const item of items) sel.add(new Option(item, item));
}
function text(label, value = '') {
  add(activeContent, 'p', label);
  const el = add(activeContent, 'input');
  el.type = 'text';
  el.value = value;
  return el;
}
function toggle(label, checked = false) {
  const el = add(activeContent, 'label', '', 'check'),
    box = add(el, 'input');
  box.type = 'checkbox';
  box.checked = checked;
  el.append(' ' + label);
  return box;
}
function styleFile(input) {
  input.hidden=true;
  const holder=add(input.parentElement,'div','','fileChoice');
  const open=add(holder,'button',input.multiple?'Выбрать файлы':'Выбрать файл');
  open.type='button';
  open.onclick=()=>input.click();
  const status=add(holder,'small',input.name==='config'?'Профиль .conf':'Нет файла');
  input.onchange=()=>{
    const names=Array.from(input.files,f=>f.name);
    status.textContent=names.length>1?'Выбрано файлов · '+names.length:names[0]||'Нет файла';
    status.title=names.join(', ');
  };
}
all('input[type=file]').forEach(styleFile);
const footer=$('buttons');
new MutationObserver(()=>{
  const count=footer.querySelectorAll('button:not([hidden])').length;
  footer.classList.toggle('single',count===1);
  footer.classList.toggle('three',count===3);
}).observe(footer,{childList:true,subtree:true,attributes:true,attributeFilter:['hidden']});
function dialog(title) {
  activeContent = content;
  $('title').textContent = title;
  content.replaceChildren();
  $('buttons').replaceChildren();
  $('report').hidden = true;
  $('message').textContent = '';
  modal.style.transform = '';
  modal.scrollTop=0;
  if (!modal.open) modal.showModal();
}
const tabs=all('input[name=tab]');
function rememberTab(){
  try { sessionStorage.setItem('tab',tabs.find(t=>t.checked)?.id || 'home'); } catch {}
}
try {
  const savedTab=tabs.find(t=>t.id===sessionStorage.getItem('tab'));
  if ($('home').checked && savedTab) savedTab.checked=true;
} catch {}
tabs.forEach(t=>t.addEventListener('change',rememberTab));
document.addEventListener('submit',rememberTab);
function reload() {
  rememberTab();
  location.replace('./');
}
$('closeDlg').onclick = () => {
  if (!busy) modal.close();
};
modal.oncancel = (e) => {
  if (busy) e.preventDefault();
};
modal.onclose = () => {
  if (refreshOnClose) reload();
};
const head = modal.querySelector('.head');
head.onpointerdown = (e) => {
  if (e.target.closest('button')) return;
  const r = modal.getBoundingClientRect(),
    prior = new DOMMatrix(getComputedStyle(modal).transform === 'none' ? undefined : getComputedStyle(modal).transform),
    x = e.clientX,
    y = e.clientY;
  head.setPointerCapture(e.pointerId);
  head.onpointermove = (v) => {
    let dx = Math.min(innerWidth - r.right, Math.max(-r.left, v.clientX - x)),
      dy = Math.min(innerHeight - r.bottom, Math.max(-r.top, v.clientY - y));
    modal.style.transform = 'translate(' + (dx+prior.e) + 'px,' + (dy+prior.f) + 'px)';
  };
  head.onlostpointercapture = () => (head.onpointermove = null);
};
function loadRules() {
  const r = state.rules;
  $('hosts').value = r.Include;
  $('exclude').value = r.Exclude;
  $('block').value = r.Block;
  $('ips').value = r.IPs;
  $('widget').checked = r.Widget;
  $('entry').value='';
  renderRules();
}
function renderRules(limit=80){
  const target=$($('kind').value), list=$('entries');
  const filter=$('filterRules').value.toLowerCase();
  const values=[...new Set(target.value.split(/[\s,]+/).filter(Boolean))];
  const matches=values.filter(s=>s.toLowerCase().includes(filter));
  $('count').textContent='Записи · '+matches.length;
  $('dirty').hidden=$('widget').checked===state.rules.Widget &&
    Object.entries({hosts:'Include',exclude:'Exclude',ips:'IPs',block:'Block'}).every(([k,v])=>$(k).value===state.rules[v]);
  list.replaceChildren();
  if (!matches.length) add(list,'p',filter?'Нет совпадений':'Список пуст');
  for(const name of matches.slice(0,limit)){
    const row=add(list,'div','','row');
    add(row,'span',name);
    const remove=add(row,'button','×');
    remove.type='button';
    remove.setAttribute('aria-label','Удалить '+name);
    remove.onclick=()=>{ target.value=values.filter(v=>v!==name).join('\n');renderRules(limit); };
  }
  if(matches.length>limit) button('Ещё…',()=>renderRules(limit+80),false,list);
}
$('kind').onchange=()=>{
  $('entry').value=$('filterRules').value='';
  $('entry').placeholder=$('kind').value==='ips'?'192.0.2.0/24':'example.org';
  renderRules();
};
$('widget').onchange=$('filterRules').oninput=()=>renderRules();
for(const id of ['filterRules','entry']) $(id).onkeydown=e=>{
  if(e.key==='Enter'){e.preventDefault();if(id==='entry')document.querySelector('[data-do=addRule]').click();}
};
function prefs() {
  return api('prefs', {
    timeout: $('timeout').value,
    interval: String($('interval').checked),
    update: String($('update').checked),
    failover: String($('failover').checked),
  });
}
function profiles() {
  dialog('Профили сети');
  const sel = add(content, 'select');
  options(sel, state.profiles);
  sel.value = state.profile;
  const name = text('Новый профиль');
  button(
    'Переключить',
    async () => {
      await api('profile', { name: sel.value });
      reload();
    },
    true,
  );
  button('Создать', async () => {
    if (state.profiles.includes(name.value.trim()))
      throw Error('Профиль уже существует');
    await api('profile', { name: name.value });
    reload();
  });
  button('Вернуть настройки до подбора', async () => {
    await api('restore');
    reload();
  });
}
async function routeApps() {
  dialog('Маршруты приложений');
  add(content,'p','Маршрут выбранных приложений');
  const modes=add(content,'div','','grid');
  let inverse=state.appInverse==='true';
  const fallback=add(content,'p');
  const direct=button('Напрямую',()=>choose(true),false,modes);
  const only=button('Через WARP',()=>choose(false),false,modes);
  function choose(v) {
    inverse=v;
    fallback.textContent=inverse?'Остальные через WARP':'Остальные напрямую';
    direct.classList.toggle('primary',v);
    only.classList.toggle('primary',!v);
  }
  choose(inverse);
  add(content,'p','Локальная сеть напрямую · системный DNS');
  const list=add(content,'textarea');
  list.placeholder='Имена процессов по одному на строку';
  list.rows=4;
  list.value=state.appNames;
  const row=add(content,'div','','row');
  const sel=add(row,'select');
  const append=button('Добавить',()=>{
    const names=new Set(list.value.split('\n').map(s=>s.trim()).filter(Boolean));
    if(sel.value) names.add(sel.value);
    list.value=[...names].join('\n');
  },false,row);
  const ready=state.routerReady;
  const fetch=button('Загрузить sing-box 1.14.11', async()=>{
    note('Загрузка с GitHub…');
    try {
      note(await api('fetchRouter'));
      state.routerReady=true;
      fetch.hidden=true;
      start.disabled=false;
    } catch(e){note(e.message)}
  },false,content);
  fetch.hidden=ready;
  add(content,'p','Маршруты действуют до выхода из GoyDPI.');
  const start=button('Подключить',async()=>{
    busy=true;
    note('Проверка WARP и прав администратора…');
    try{
      const result=await api('appRouting',{names:list.value,inverse:String(inverse)});
      state.appNames=list.value;
      state.appInverse=String(inverse);
      note(result);
    }finally{busy=false}
  },true);
  start.disabled=!ready;
  button('Отключить',async()=>note(await api('browserStop')));
  const items=await api('installedApps');
  options(sel,[...new Set(items||[])].sort());
  append.disabled=!sel.options.length;
}
function listEditor(){
  const target=$($('kind').value);
  dialog('Добавить в список');
  const values=add(content,'textarea');
  values.placeholder=$('kind').value==='ips'?'192.0.2.0/24':'example.org';
  values.rows=6;
  button('Добавить',()=>{
    const entries=(target.value+'\n'+values.value).split(/\s+/).filter(Boolean);
    target.value=[...new Set(entries)].join('\n');renderRules();
    modal.close();
    note('Нажмите «Применить», чтобы сохранить список.');
  },true);
  values.focus();
}

function warpEdit(endpointOnly=false) {
  dialog(endpointOnly?'Сервер WARP':'Маршруты WARP');
  if(endpointOnly){
    const target=text('Сервер и UDP-порт',state.endpoint);
    button('Применить', async()=>{
      await api('warpEdit',{Endpoint:target.value,MTU:state.mtu,DNS:state.resolvers,routes:state.routes});
      reload();
    },true);
    return;
  }
  const ep = text('Сервер и UDP-порт', state.endpoint),
    mtu = text('MTU', state.mtu),
    dns = text('DNS через запятую', state.resolvers);
  add(content, 'p', 'Подсети · пусто для всего трафика профиля');
  const routes = add(content, 'textarea');
  routes.rows = 3;
  routes.value = state.routes;
  const shortcuts=add(content,'div','','grid');
  button('Только Telegram', () => (routes.value = 'telegram'), false, shortcuts);
  button('Весь трафик', () => (routes.value = ''), false, shortcuts);
  button(
    'Применить',
    async () => {
      await api('warpEdit', {
        Endpoint: ep.value,
        MTU: mtu.value,
        DNS: dns.value,
        routes: routes.value,
      });
      reload();
    },
    true,
  );
}
const names = {
  auto: 'Автонастройка GoyDPI',
  pick: 'Подбор стратегий',
  warpPick: 'Расширенный подбор WARP',
  dnsPick: 'DNS WARP',
  generate: 'Генератор WARP',
};
function configure(op) {
  if (op==='generate' && state.endpoint) return note('Создайте отдельный профиль сети для нового ключа.');

  dialog(names[op]);
  let external, current, template, autoDNS, dnsMode,
    create,
    start,
    ports,
    mtus,
    servers,
    systemd,
    connect, compare, packet, flowUpdate, tcpRoute,
    region,
    mode;
  const steps = ['Списки', 'Стратегия', 'WARP', 'DNS WARP', 'Режим', 'Подключение', 'Telegram'],
    rows = [];
  if (op === 'auto')
    for (const s of steps) {
      const row = add(content, 'div', '', 'row');
      add(row, 'span', s);
      const status = add(row, 'small', 'Ожидает');
      if (s !== 'Режим') button('↻', () => launch('stage', s), false, row);
      rows.push(status);
    }
  if (op === 'auto' && !state.endpoint) {
    create = toggle('Зарегистрировать WARP у Cloudflare');
    add(content, 'p', 'Без WARP пропустим DNS и Telegram.');
  }
  if (op === 'auto') {
    compare = toggle('Сравнить и включить лучший режим',true);
    connect = toggle('Подключить системный WARP');
    add(content,'p','Реле Telegram работает через WARP.');
    activeContent = add(content, 'details');
    add(activeContent, 'summary', 'Параметры WARP и прокси');
  }
  if (op === 'pick' || op === 'auto')
    start = toggle('Запустить выбранный прокси', true);
  if (start) {
    flowUpdate=toggle('Обновить стратегии Flowseal');
    tcpRoute=toggle(state.routerReady?'Системный TCP через sing-box':'Загрузить sing-box для системного TCP');
  }
  if (compare) {
    if (state.os==='Linux') packet = toggle(state.packetReady?'Сравнить zapret1 и zapret2 · Polkit':'Загрузить и сравнить zapret1 и zapret2');
    compare.onchange = () => {
      start.disabled = compare.checked;
      if (packet) packet.disabled = !compare.checked;
      tcpRoute.disabled = !compare.checked && (connect.checked || !start.checked);
      connect.parentElement.lastChild.textContent = compare.checked ? ' Учитывать системный WARP' : ' Подключить системный WARP';
    };
    start.onchange=connect.onchange=compare.onchange;
    compare.onchange();
  }
  if (state.os === 'Linux' && op === 'pick') {
    systemd = toggle('Сравнить системные zapret1 и zapret2');
    systemd.onchange = () => {
      start.disabled = systemd.checked;
      tcpRoute.disabled = systemd.checked || !start.checked;
      flowUpdate.disabled = systemd.checked;
    };
    add(
      activeContent,
      'p',
      'Проверка изменит маршруты сети.',
    );
    add(activeContent,'p','Лучшая служба останется включённой.',
    );
  }
  if (op==='generate' && !state.endpoint) {
    if (!create)
      create = toggle('Зарегистрировать WARP у Cloudflare', op === 'generate');
    external = toggle('Внешний генератор вместо Cloudflare');
    external.onchange = () => {
      if (external.checked) create.checked = false;
    };
    create.onchange = () => {
      if (create.checked) external.checked = false;
    };
    add(activeContent, 'p', 'Внешний генератор знает закрытый ключ.');
    region = add(activeContent, 'select');
    region.add(new Option('Сервер из профиля', ''));
    for (const k of Object.keys(state.regions)) region.add(new Option(k, k));
    mode = add(activeContent, 'select');
    for (const [k, v] of [
      ['', 'Стандартный'],
      ['1', 'WARP Generation № 1'],
      ['2', 'WARP Generation № 2'],
      ['3', 'WARP Generation № 3'],
    ])
      mode.add(new Option(v, k));
  }
  if (op === 'auto' || op === 'warpPick') {
    if(state.endpoint){
      current=toggle('Текущий профиль',true);
      template=toggle('Новый профиль из шаблона');
    }
    if(!create)create=toggle('Новая регистрация Cloudflare',!state.endpoint);
    external=toggle('WARP Generation · 3 варианта');
    const warning=add(activeContent,'p','Генератор знает закрытый ключ.');
    warning.hidden=true;
    external.onchange=()=>warning.hidden=!external.checked;
    function trial(label,suggested){
      const line=add(activeContent,'div','','row trial');
      add(line,'span',label);
      const sel=add(line,'select');
      sel.add(new Option('Авто · '+suggested,suggested));
      sel.add(new Option('Из профиля',''));
      sel.add(new Option('Вручную','manual'));
      const input=add(activeContent,'input');
      input.type='text';input.placeholder=suggested;input.hidden=true;
      sel.onchange=()=>input.hidden=sel.value!=='manual';
      return {get value(){return input.hidden?sel.value:input.value.trim()}};
    }
    ports=trial('UDP-порты','2408, 500, 4500');
    mtus=trial('MTU','1280, 1360');
    if(op==='warpPick')autoDNS=toggle('Автоподбор DNS WARP',true);
  }
  if (op === 'auto' || op === 'dnsPick'||op==='warpPick') {
    const dnsBox=add(activeContent,'div');
    if(autoDNS)autoDNS.onchange=()=>dnsBox.hidden=!autoDNS.checked;
    dnsMode=add(dnsBox,'select');
    dnsMode.add(new Option('DNS WARP · Автоматически','auto'));
    dnsMode.add(new Option('DNS WARP · Вручную','manual'));
    activeContent=add(dnsBox,'div');
    const manual=activeContent;
    manual.hidden=true;
    dnsMode.onchange=()=>manual.hidden=dnsMode.value!=='manual';
    servers = text('DNS для проверки', '1.1.1.1, 8.8.8.8, 5.175.161.40');
    const choices = add(activeContent, 'select');
    choices.add(new Option('Добавить из каталога', ''));
    for (const [ip, name] of Object.entries(state.dns).sort((a, b) =>
      a[1].localeCompare(b[1]),
    ))
      choices.add(new Option(name + ' · ' + ip, ip));
    choices.onchange = () => {
      if (choices.value)
        servers.value += (servers.value ? ', ' : '') + choices.value;
      choices.value = '';
    };
  }
  activeContent = content;
  const go = button(
    op === 'generate' ? 'Создать' : op==='dnsPick'?'Подобрать DNS':op==='warpPick'?'Начать подбор':'Начать',
    () => launch(op),
    true,
  );
  const cancel = button('Остановить', () => api('cancel'));
  cancel.hidden = true;
  const exp = button('Экспорт .txt', async () => note(await api('report')));
  exp.hidden = true;
  function progress(s) {
    $('report').hidden = false;
    $('report').textContent = s;
    $('report').scrollTop = $('report').scrollHeight;
    rows.forEach((v, i) => {
      const line = s
        .split('\n')
        .filter((l) => l.startsWith(steps[i] + ' · '))
        .pop();
      if (line) {
        v.textContent = line.slice(steps[i].length + 3);
        v.dataset.state=/готово/i.test(line)?'ok':/ошиб|пропущ|не удалось/i.test(line)?'error':'';
      }
    });
  }
  const compatValue = () => mode?.value || '';
  async function launch(mode, step = '') {
    if (busy) return;
    if (mode === 'generate' && !create?.checked && !external?.checked)
      throw Error('Выберите способ регистрации');
    if(mode==='warpPick'&&![current,template,create,external].some(x=>x?.checked))throw Error('Выберите источник WARP');
    if(dnsMode?.value==='manual'&&!servers.value.trim()&&(!autoDNS||autoDNS.checked))throw Error('Укажите DNS');
    busy = true;
    for (const btn of content.querySelectorAll('button')) btn.disabled = true;
    cancel.hidden = false;
    go.hidden = true;
    exp.hidden = true;
    $('message').textContent = '';
    $('closeDlg').disabled = true;
    rows.forEach((x) => (x.textContent = 'Ожидает'));
    const t = setInterval(async () => {
      try {
        const s = await (await fetch('progress')).json();
        if (busy) progress(s);
      } catch {}
    }, 500);
    try {
      const report = await api(mode, {
        step,
        region: region?.value || '',
        mode: compatValue(),
        tcpRoute:String(!!tcpRoute?.checked && !tcpRoute.disabled),
        flow: String(!!flowUpdate?.checked),
        compare: String(!!compare?.checked),
        packet: String(!!packet?.checked && !!compare?.checked),
        connect: String(!!connect?.checked || step === 'Подключение'),
        systemd: String(!!systemd?.checked),
        choice: $('choice').value,
        ports: ports?.value || '',
        mtus: mtus?.value || '',
        servers: dnsMode?.value==='manual'?servers.value:'',
        autoDNS:String(!!autoDNS?.checked),
        start: String(!!start?.checked),
        current:String(current?.checked!==false),
        template:String(!!template?.checked),
        direct:String(!!create?.checked),
        generate: String(!!create?.checked || !!external?.checked),
        external: String(!!external?.checked),
      });
      progress(report);
      refreshOnClose = true;
      exp.hidden = mode === 'generate';
    } finally {
      clearInterval(t);
      busy = false;
      for (const btn of content.querySelectorAll('button'))
        btn.disabled = false;
      cancel.hidden = true;
      go.hidden = false;
      $('closeDlg').disabled = false;
    }
  }
}
async function health(via = 'system') {
  if (checking || busy) return;
  checking = true;
  try {
    all('.last').forEach((el) => (el.textContent = 'Проверка…'));
    const rows = await api('health', { via });
    const stamp =
      (via === 'proxy' ? 'Прокси' : 'Система') +
      ' · ' +
      new Date().toLocaleTimeString();
    latest =
      stamp + '\n' + rows.map((v) => v.Name + ' · ' + v.Status).join('\n');
    all('.last').forEach((el) => (el.textContent = stamp));
    for (const box of all('.health')) {
      box.replaceChildren();
      for (const r of rows) {
        const line = add(box, 'div', '', 'row');
        add(line, 'span', r.Name);
        add(line, 'small', r.Status).style.color = r.Status.startsWith('HTTP 2')
          ? '#65e4b7'
          : '#ffc77a';
      }
    }
  } finally {
    checking = false;
  }
}
function tgState(on) {
  $('tgState').textContent = on ? ($('tgWarp').checked ? 'Через WARP' : 'Системная сеть') : 'Выключен';
  $('tgWarp').disabled = on || state.warpActive;
  $('tgSwitch').textContent = on ? 'Остановить' : 'Запустить прокси';
  $('tgSwitch').dataset.do = on ? 'tgStop' : 'tgStart';
}
async function action(op) {
  if (names[op]) return configure(op);
  switch (op) {
    case 'ai':{
      dialog('Проверка ChatGPT и Gemini');
      const status=add(content,'p','Проверка через WARP…');
      status.style.whiteSpace='pre';
      try{status.textContent=await api('ai')}catch(e){status.textContent=e.message}
      return;
    }
    case 'telegramServer':{
      dialog('Сервер прокси Telegram');
      const panel=$('telegramTools');
      content.append(panel);
      panel.hidden=false;
      modal.addEventListener('close',()=>{
        panel.hidden=true;
        $('tgState').parentNode.parentNode.append(panel);
      },{once:true});
      button('Готово',()=>modal.close(),true);
      return;
    }
    case 'catalog':{
      const target=$($('kind').value);
      if(target.id==='ips')throw Error('Выберите список доменов');
      dialog('Каталог Tachyon');
      const filter=text($('kind').selectedOptions[0].text);
      filter.placeholder='Поиск по названию и группе';
      const rows=add(content,'div','','tachyon');
      const selected=new Set();
      const names={regional:'Региональные ограничения',ai:'ИИ и ассистенты',social:'Общение и соцсети',media:'Видео, музыка и медиа',gaming:'Игры и платформы',tech:'Приложения и разработка',infra:'CDN, облака и DNS'};
      function category(e){
        if(e.recommended_action==='direct')return 'Напрямую';
        if(e.recommended_action==='block')return /^(ads_|android_ads_block|xiaomi_smarttv_ads|win_spy|telemetry_mobile_block)/.test(e.ID)?'Реклама и телеметрия':'Блокировка угроз и контента';
        if(e.Group==='internal')return e.ID==='google_meet'?names.social:names.regional;
        return names[e.Group]||'Другие сервисы';
      }
      const apply=button('Добавить',async()=>{
        if(!selected.size)throw Error('Выберите наборы');
        const entries=new Set(target.value.split(/[\s,]+/).filter(Boolean));
        for(const name of selected){
          const list=await api('group',{name});
          for(const d of list.split('\n'))if(d)entries.add(d);
        }
        target.value=[...entries].join('\n');
        $('filterRules').value='';
        renderRules();
        modal.close();
        note('Нажмите «Применить» для сохранения.');
      },true);
      function update(){
        rows.replaceChildren();
        const q=filter.value.trim().toLowerCase();
        let last='';
        for(const e of [...state.tachyon].sort((a,b)=>category(a).localeCompare(category(b),'ru'))){
          const group=category(e);
          if(![group,e.Title,e.Description,e.ID].join(' ').toLowerCase().includes(q))continue;
          if(last!==group){add(rows,'div',group,'groupTitle');last=group;}
          const row=add(rows,'label','','setRow');
          const box=add(row,'input');box.type='checkbox';box.checked=selected.has(e.ID);
          box.onchange=()=>{
            if(box.checked)selected.add(e.ID);else selected.delete(e.ID);
            apply.textContent='Добавить · '+selected.size;
          };
          const title=add(row,'div',e.Title.split(' — ')[0]||e.ID,'setName');
          title.title=e.Title+' · '+e.Description;
          const meta=add(row,'div','','setMeta');
          add(meta,'div',((e.Counts.domain||0)+(e.Counts.domain_suffix||0)).toLocaleString('ru')+' дом.');
          add(meta,'div',({direct:'Напрямую',block:'Блокировка',proxy:'Прокси'})[e.recommended_action]||'');
        }
        if(!last)add(rows,'p','Нет совпадений');
      }
      filter.oninput=update;update();
      return;
    }
    case 'shareRules':{
      dialog('Поделиться настройками');
      add(content,'p','Списки и сервисы виджета.');
      add(content,'p','Ключи WARP не экспортируются.');
      const file=add(content,'input');
      file.type='file';file.accept='.json,.txt';styleFile(file);
      button('Экспорт JSON',async()=>note(await api('exportRules')),true);
      button('Импорт',async()=>{
        const f=file.files[0];
        if(!f||f.size>10000000)throw Error('Выберите файл до 10 МБ');
        const r=JSON.parse(await f.text());
        if(!r||!['Include','Exclude','IPs','Block'].every(k=>typeof r[k]==='string')||typeof r.Widget!=='boolean')throw Error('Нужен файл списков GoyDPI');
        for(const [id,key] of Object.entries({hosts:'Include',exclude:'Exclude',ips:'IPs',block:'Block'}))$(id).value=r[key];
        $('widget').checked=r.Widget;renderRules();
        modal.close();
        note('Проверьте списки и нажмите «Применить».');
      });
      return;
    }
    case 'importStrategies':{
      dialog('Стратегии zapret1 и zapret2');
      button('Обновить Flowseal',async()=>{
        note('Получаем стратегии…');
        note(await api('release',{repo:'Flowseal/zapret-discord-youtube',download:'true'}));
        refreshOnClose=true;
      },false,content);
      add(content,'p','Ручной импорт заменит предыдущий.');
      add(content,'p','Импортируем только разделение TCP.');
      add(content,'p','Сброс удалит оба набора.');
      const files=add(content,'input');
      files.type='file';files.accept='.bat,.txt';files.multiple=true;styleFile(files);
      button('Импортировать',async()=>{
        const inputs=Array.from(files.files);
        if(!inputs.length)throw Error('Выберите файлы .bat или .txt');
        if(inputs.reduce((n,f)=>n+f.size,0)>1048576)throw Error('Лимит · 1 МБ');
        const raw=(await Promise.all(inputs.map(f=>f.text()))).join(' --new ');
        note(await api('importStrategies',{raw}));
        refreshOnClose=true;
      },true);
      button('Сбросить',async()=>{note(await api('importStrategies',{reset:'true'}));refreshOnClose=true});
      return;
    }
    case 'routeApps':return routeApps();
    case 'endpoint':return warpEdit(true);
    case 'addRule':{
      const value=$('entry').value.trim(), target=$($('kind').value);
      if(!value)return listEditor();
      target.value=value+'\n'+target.value;
      $('entry').value=$('filterRules').value='';
      return renderRules();
    }
    case 'pasteRules':{
      const target=$($('kind').value);
      try{
        const data=await navigator.clipboard.readText();
        target.value=[...new Set((target.value+'\n'+data).split(/\s+/).filter(Boolean))].join('\n');
      renderRules();
      }catch{listEditor();note('Вставьте текст с клавиатуры.')}
      return;
    }
    case 'browser':
      return note(await api('browser', { browser: $('browser').value }));
    case 'profiles':
      return profiles();
    case 'replace':
      note(await api(op, { preset: preset.value }));
      reload();
      return;
    case 'warpEdit':
      return warpEdit();
    case 'serviceDNS': {
      dialog('DNS по сервисам');
      add(content, 'p', 'Для прокси и браузера с WARP.');
      const selects = {};
      for (const [key, name, label] of [
        ['default', 'Default', 'Основной'],
        ['chat', 'ChatGPT', 'ChatGPT'],
        ['gemini', 'Gemini', 'Gemini'],
      ]) {
        add(content, 'p', label);
        const sel = add(content, 'select');
        selects[key] = sel;
        sel.add(
          new Option(key === 'default' ? 'По умолчанию' : 'Как основной', ''),
        );
        for (const [ip, n] of Object.entries(state.allDNS).sort((a, b) =>
          a[1].localeCompare(b[1]),
        ))
          sel.add(new Option(n + ' · ' + ip, ip));
        sel.value = state.serviceDNS[name];
      }
      const submit = async (save) => {
        const s = await api('serviceDNS', {
          save: String(save),
          default: selects.default.value,
          chat: selects.chat.value,
          gemini: selects.gemini.value,
        });
        $('report').hidden = false;
        $('report').textContent = s;
        if (save) state = await api('state');
      };
      button('Проверить', () => submit(false));
      button('Применить', () => submit(true), true);
      return;
    }
    case 'route': {
      dialog('Маршрут сайта');
      const site = text('Домен или IP', 'youtube.com');
      button(
        'Проверить',
        async () => {
          $('report').hidden = false;
          $('report').textContent = await api('route', { site: site.value });
        },
        true,
      );
      return;
    }
    case 'health':
      return health();
    case 'proxyCheck':
      return health('proxy');
    case 'healthReport':
      if (checking || !latest) throw Error('Дождитесь проверки');
      return note(await api(op, { text: latest }));
    case 'export':
      return note(await api('report'));
    case 'group': {
      const k = $('kind').value;
      if (k === 'ips') throw Error('Выберите список доменов');
      const list = await api('group', { name: $('group').value });
      $(k).value = ($(k).value + '\n' + list).trim();
      renderRules();
      return note('Список добавлен. Нажмите «Применить».');
    }
    case 'resetRules':
      return loadRules();
    case 'checkRules':
    case 'rules': {
      const args = { widget: String($('widget').checked) };
      for (const k of ['hosts', 'exclude', 'ips', 'block'])
        args[k] = $(k).value;
      if(op==='checkRules')return note(await api(op,args));
      note(await api('rules', args));
      state.rules = (await api('state')).rules;
      loadRules();
      return;
    }
    case 'tcpRoute':
    case 'tcpDirect':
      if (op==='tcpRoute' && !state.routerReady) await api('fetchRouter');
      await api(op);
      reload();
      return;
    case 'packetFetch':
    case 'packetStart':
    case 'packetStop':
      await api(op, {mode: $('packetSelect').value});
      reload();
      return;
    case 'tgStart':
    case 'tgStop':
      note(await api(op, { choice: $('choice').value, tgWarp: String($('tgWarp').checked) }));
      state.tg = op === 'tgStart';
      tgState(state.tg);
      return;
    case 'tgOpen':
    case 'tgLocal':
    case 'tgCheck':
      return note(
        await api(op === 'tgLocal' ? 'tgOpen' : op, {
          link: op === 'tgLocal' ? '' : $('link').value,
        }),
      );
    case 'tgRelays': {
      const list = (await api(op)).split('\n');
      options($('choice'), ['', ...list]);
      $('choice').options[0].text = 'Автоматически';
      return;
    }
    case 'tgFind': {
      $('public').replaceChildren();
      const lines = (await api(op)).split('\n');
      for (const line of lines) {
        const [ms, link] = line.split(' ');
        button(
          new URL(link).searchParams.get('server') + ' · ' + ms + ' мс',
          () => ($('link').value = link),
          false,
          $('public'),
        );
      }
      return;
    }
    case 'speed':
      $('rate').textContent = await api('speed');
      return;
    case 'engines': {
      dialog('Обновления движков');
      const engines = [['tpws','bol-van/zapret']];
      if (state.os === 'Linux') engines.push(['ciadpi','hufrea/byedpi']);
      for (const [bin,repo] of engines) {
        const row = add(content,'div','','row');
        const status = add(row,'span',repo);
        button('Обновить', async () => {
          status.textContent = 'Проверка…';
          try { status.textContent = await api('release',{repo,download:'true'}); }
          catch(e) { status.textContent = e.message; }
        },true,row);
        button('Сброс',async () => {status.textContent = await api('resetEngine',{bin});},false,row);
        status.textContent = await api('release',{repo});
      }
      return;
    }
    case 'release':
    case 'download':
    case 'z1':
    case 'z2': {
      const s = await api('release', {
        repo:
          op === 'z1' ? 'bol-van/zapret' : op === 'z2' ? 'bol-van/zapret2' : '',
        download: String(op === 'download'),
      });
      $('releaseInfo').textContent = s;
      return note(s);
    }
    case 'github': {
      dialog('Диагностика GitHub');
      for (const repo of [
        'goyda-labs/goy-dpi',
        'bol-van/zapret',
        'bol-van/zapret2',
      ]) {
        const row = add(content, 'p', repo + ' …');
        try {
          row.textContent = await api('release', { repo });
        } catch (e) {
          row.textContent = repo + ' · ' + e.message;
        }
      }
      return;
    }
    case 'startup':
    case 'noStartup':
      return note(await api('startup', { enabled: String(op === 'startup') }));
    case 'serviceInstall':
    case 'serviceRemove':
    case 'serviceStart':
    case 'serviceStop':
    case 'serviceStatus':
      return note(
        await api('service', {
          name: $('service').value,
          verb: op.slice(7).toLowerCase(),
        }),
      );
    default:
      note(await api(op));
  }
}
for (const btn of all('[data-do]'))
  btn.onclick = run(async () => {
    btn.disabled = true;
    try {
      await action(btn.dataset.do);
    } finally {
      btn.disabled = false;
    }
  });
for (const control of all('[data-window]')) {
  const bridge = window.webkit?.messageHandlers?.windowMode;
  if (bridge) {
    control.hidden = false;
    control.onclick = () => bridge.postMessage(control.dataset.window);
  }
}
document.addEventListener('mouseover', (event) => {
  const item=event.target.closest('small,p,h2,span,pre,#toast,.error');
  if(item && item.scrollWidth>item.clientWidth) item.title=item.textContent;
  else if(item) item.removeAttribute('title');
});
const preset = document.querySelector('[name=preset]');
preset.onchange = () => {
  if (!state?.running && !state?.packetName)
    $('engine').textContent = preset.selectedOptions[0].text
      .split(' · ')
      .slice(0, 2)
      .join(' · ');
};
preset.onchange();
let previous = 0,
  previousAt = performance.now();
const flow = [];
async function stats() {
  try {
    const [bytes, warp, browser, total, notice, live] = await (
      await fetch('stats')
    ).json();
    if (live && !busy && !modal.open) {
      if (!live.tcp && state.tcpRoute) {
        state.tcpRoute=false;
        $('tcpStatus').textContent='Отключён';
        $('tcpButton').textContent='Включить';
        $('tcpButton').dataset.do='tcpRoute';
        note('Системный TCP отключён');
      }
      if (live.packet && state.packetName && state.packetName!==live.packet) {
        state.packetName=live.packet;
        $('packetStatus').textContent=live.packet;
        $('engine').nextElementSibling.textContent=live.packet;
        $('packetSelect').value=String(state.packetModes.indexOf(live.packet));
      }
      if (state.packetName && !live.packet) {
        $('engine').nextElementSibling.textContent = 'Отключён';
        $('packetStatus').textContent = 'Отключён';
        state.packetName = '';
        $('packetSelect').disabled = false;
        document.querySelector('[data-do=packetStart]').hidden = false;
        for (const btn of all('[data-do=packetStop]')) btn.hidden = true;
        const top = document.querySelector('button[value=start]');
        top.removeAttribute('data-do');
        top.onclick=null;
        top.type='submit';
        top.hidden=false;
        top.textContent='Запустить';
        preset.onchange();
      }
      if (!live.tg && state.tg) {
        state.tg=false;
        tgState(false);
      }
    }
    if (notice) note(notice);
    $('bytes').textContent = bytes;
    if (warp) for (const el of all('.traffic')) el.textContent = warp;
    $('browserStatus').textContent = browser || 'Отключено';
    const now = performance.now(),
      rate =
        (Math.max(0, total - previous) * 8) /
        Math.max(1, now - previousAt) /
        1000;
    previousAt = now;
    previous = total;
    flow.push(rate);
    if (flow.length > 36) flow.shift();
    $('instant').textContent = rate.toFixed(2) + ' Мбит/с';
    $('flow').replaceChildren();
    const max = Math.max(0.01, ...flow);
    for (const n of flow)
      add($('flow'), 'i').style.height = Math.max(2, (n / max) * 50) + 'px';
  } catch {}
}
const historyPoints = [];
async function metrics() {
  if (busy || checking || modal.open || document.hidden) return;
  try {
    const v = await api('metrics');
    const n = parseFloat(v.Ping) || 0;
    historyPoints.push(n);
    if (historyPoints.length > 36) historyPoints.shift();
    $('pingGraph').replaceChildren();
    const max = Math.max(1, ...historyPoints);
    for (const x of historyPoints) {
      const bar = add($('pingGraph'), 'i');
      bar.style.height = Math.max(2, (x / max) * 50) + 'px';
      bar.title = x + ' мс';
      if (!x) bar.style.background = '#ff8a87';
    }
    for (const grid of all('.tiles'))
      grid
        .querySelectorAll('strong')
        .forEach((el, i) => (el.textContent = [v.Ping, v.Jitter, v.Loss][i]));
  } catch {}
}
run(async () => {
  state = await api('state');
  $('version').textContent = state.version;
  $('tgWarp').checked = !state.tg || state.tgWarp;
  $('tcpPanel').hidden=!state.running;
  $('tcpButton').dataset.do=state.tcpRoute?'tcpDirect':'tcpRoute';
  $('tcpStatus').textContent=state.tcpRoute?'Включён':'Выключен';
  $('tcpButton').textContent=state.tcpRoute?'Отключить':state.routerReady?'Включить':'Загрузить sing-box и включить';
  $('packetPanel').hidden = state.os !== 'Linux';
  $('packetStatus').textContent = state.packetName || 'Выключен';
  for (const [i,name] of state.packetModes.entries()) $('packetSelect').add(new Option(name,i));
  $('packetSelect').value = state.packetMode || '0';
  $('packetSelect').hidden = !state.packetReady;
  document.querySelector('[data-do=packetStart]').textContent=state.packetName?'Применить стратегию':'Включить zapret';
  document.querySelector('[data-do=packetFetch]').hidden = state.packetReady;
  document.querySelector('[data-do=packetStart]').hidden = !state.packetReady;
  document.querySelector('[data-do=packetStop]').hidden = !state.packetName;
  if (state.packetName) {
    const top = document.querySelector('button[value=start]');
    $('engine').textContent = 'Системный режим';
    $('engine').nextElementSibling.textContent = state.packetName;
    top.type='button';
    top.dataset.do='packetStop';
    top.textContent='Остановить';
    top.onclick=run(() => action('packetStop'));
  }
  $('autostart').checked=state.startup;
  $('trayStart').checked=state.tray;
  $('trayStart').disabled=!state.startup;
  for(const key of ['autostart','trayStart']) $(key).onchange=run(async()=>{
    try{
      note(await api('startup',{enabled:String($('autostart').checked),tray:String($('trayStart').checked)}));
      $('trayStart').disabled=!$('autostart').checked;
    } catch(e){$(key).checked=!$(key).checked;throw e}
  });
  const scores = JSON.parse(state.scores || '{}');
  for (const opt of preset.options) {
    const active = state.running && opt.selected;
    const card = add($('cards'), 'section', '', 'row strategy' + (active ? ' active' : ''));
    const title = add(card,'div');
    add(title,'span',opt.text);
    const score = scores[opt.value];
    if (!score) add(title,'small','Ещё не проверялась');
    else {
      const fields=score.split(' · ');
      add(title,'small',fields.slice(0,2).join(' · '));
      if(fields.length>2) add(title,'small',fields.slice(2).join(' · '));
    }
    const toggle = button(active ? 'Активна' : 'Включить', async () => {
      if (state.running) {
        note(await api('replace', {preset: opt.value}));
        reload();
      } else {
        preset.value = opt.value;
        document.querySelector('[name=action][value=start]').click();
      }
    }, false, card);
    toggle.disabled = active || !!state.packetName || state.tcpRoute;
  }
  $('legacy').hidden = true;
  $('version').style.fontSize = '12px';
  document.querySelector('[name=target]').onkeydown = (e) => {
    if (e.key === 'Enter') {
      e.preventDefault();
      document.querySelector('.net [value=ping]').click();
    }
  };
  const profileButton = document.querySelector('[data-do=profiles]');
  profileButton.textContent = 'Профили сети · ' + state.profile + ' ▾';
  profileButton.title = 'Профили сети';
  profileButton.style.cssText =
    'max-width:100%;overflow:hidden;text-overflow:ellipsis';
  options($('browser'), state.browsers || []);
  if (!state.browsers?.length) {
    $('browser').add(new Option('Нет поддерживаемых браузеров', ''));
    document.querySelector('[data-do=browser]').disabled = true;
  }
  $('reserves').textContent = state.reserves
    ? 'Резерв · ' + state.reserves
    : '';

  document.querySelector('[data-do=install]').hidden = state.installed;
  if (state.installed)
    document.querySelector('[data-do=download]').textContent =
      'Установить обновление';
  else
    $('update').parentElement.lastChild.textContent =
      ' Скачивать новую версию при запуске';
  if (state.choice) {
    $('choice').add(new Option(state.choice, state.choice, true, true));
  }
  loadRules();
  options($('group'), state.groups);
  $('linux').hidden = state.os !== 'Linux';
  tgState(state.tg);
  $('timeout').value = state.timeout;
  $('interval').checked = state.interval === 'true';
  $('update').checked = state.update === 'true';
  $('failover').checked = state.failover === 'true';
  for (const key of ['timeout', 'interval', 'update', 'failover'])
    $(key).onchange = run(prefs);
  await stats();
  setInterval(stats, 2500);
  metrics();
  setInterval(metrics, 8000);
  setInterval(() => {
    if ($('interval').checked && !modal.open) run(health)();
  }, 30000);
  if (
    $('update').checked &&
    !state.warpActive &&
    !state.tg &&
    !state.running && !state.packetName &&
    !sessionStorage.updateChecked
  ) {
    sessionStorage.updateChecked = 'yes';
    await action('download');
  }
})();
