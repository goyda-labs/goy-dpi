// Run in the application's WebKit view with a clean temporary profile.
(async () => {
  const wait = () => new Promise(resolve => setTimeout(resolve, 180));
  const check = (el, name) => {
    if (!el.clientWidth || el.scrollWidth > el.clientWidth + 1)
      throw Error(name + ' overflow');
    for (const item of el.querySelectorAll('button,summary,h2,small,p,label,span,.row,.grid')) {
      if (!item.clientWidth) continue;
      if (item.scrollWidth > item.clientWidth + 1 && getComputedStyle(item).overflowX !== 'auto')
        throw Error(name + ': ' + item.innerText);
    }
  };
  const id = name => document.getElementById(name);
  for (const tab of ['home','strategies','lists','tests','net','more']) {
    id(tab).click();
    await wait();
    const page=document.querySelector('article.'+tab);
    check(page,tab);
    if (sessionStorage.getItem('tab')!==tab && tab!=='home') throw Error('tab storage');
    if(tab==='lists'){
      id('entry').value='example.org';
      page.querySelector('[data-do=addRule]').click();
      await wait();
      if(id('dirty').hidden || !id('entries').textContent.includes('example.org')) throw Error('add rule');
      check(page,'rule editor');
      id('entries').querySelector('button').click();
      if(id('entries').textContent.includes('example.org')) throw Error('remove rule');
      page.querySelector('[data-do=resetRules]').click();
    }
    if (tab==='strategies') {
      const title=page.querySelector('.strategy span');
      title.textContent='Длинная стратегия '.repeat(8);
      const score=page.querySelector('.strategy small');
      score.textContent='7/7 сервисов · 12345 мс · 10000 Мбит/с';
      check(page,tab);
      if (title.offsetHeight>24 || score.offsetHeight>24) throw Error('strategy wrapped');
    }
  }
  for(const name of ['profiles','auto','pick','warpPick','dnsPick','generate','importStrategies','routeApps','telegramServer','catalog','shareRules','serviceDNS','warpEdit','endpoint','route','addRule','telegramServer']){
    document.querySelector('[data-do='+name+']').click();
    await wait();
    const modal=id('modal');
    if(!modal.open) throw Error(name+' closed');
    for(const details of modal.querySelectorAll('details')) details.open=true;
    if(name==='catalog'){
      const boxes=modal.querySelectorAll('.setRow input');
      if(boxes.length<100)throw Error('Missing Tachyon sets');
      boxes[0].click();boxes[1].click();
      const query=modal.querySelector('input[type=text]');
      query.value='видео';query.oninput();
      if(!modal.querySelector('.setRow'))throw Error('Group search');
      query.value='';query.oninput();
      if(modal.querySelectorAll('.setRow input:checked').length!==2)throw Error('Selection lost');
    }
    if(name==='warpPick'){
      const trials=modal.querySelectorAll('.trial select');
      if(trials.length!==2||trials[1].value!=='1280, 1360')throw Error('WARP defaults');
      trials[0].value='manual';trials[0].onchange();
      if(trials[0].parentNode.nextElementSibling.hidden)throw Error('Manual UDP');
    }
    check(modal,name);
    id('message').textContent='Очень длинный результат проверки '.repeat(5);
    check(modal,name);
    if(id('message').offsetHeight>35) throw Error(name+' wrapped');
    modal.close();
    await wait();
  }
  document.title='layout passed';
})().catch(err=>{document.title=String(err)});
