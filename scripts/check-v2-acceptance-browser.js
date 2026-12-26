// Playwright CLI run-code 的函数体。config由本轮隔离环境生成，不含服务凭证或JWT。
const results = [];
const assert = (name, condition) => { if (!condition) throw new Error(name); results.push(name); };
await page.getByRole('button', { name: '智能采购', exact: true }).click();
await page.getByRole('button', { name: '登录并开始采购', exact: true }).click();
await page.getByRole('textbox', { name: '用户名', exact: true }).fill(config.username);
await page.getByRole('textbox', { name: '密码', exact: true }).fill(config.password);
await page.getByRole('button', { name: '登录', exact: true }).click();
const picker = page.getByRole('combobox', { name: '采购会话', exact: true });
await picker.waitFor();
const choose = async (id, count) => {
  await picker.locator('option:not([disabled])').first().waitFor({state:'attached'});
  // 完整模型评测会产生超过一页的会话，使用实际分页交互寻找旧场景。
  for(let pageNumber=0;await picker.locator(`option[value="${id}"]`).count()===0;pageNumber++){
    if(pageNumber===10)throw new Error('fixture conversation missing after pagination: '+id);
    const more=page.getByRole('button',{name:'加载更多采购会话',exact:true});
    await more.click();
    await page.waitForFunction(()=>!document.querySelector('button.load-more:disabled'),undefined,{timeout:15000});
  }
  await picker.selectOption(id);
  await page.waitForFunction(({id,count}) => {
    const select=document.querySelector('select[aria-label="采购会话"]');
    return select?.value===id && !document.querySelector('.procurement-content > [role="status"].muted') && document.querySelectorAll('.plan-option').length===count;
  }, {id,count}, {timeout:20000});
};
await choose(config.cases.normal,3);
const cards=page.locator('.plan-option');
if(config.cases.interrupted){
  await choose(config.cases.interrupted,3);
  await page.getByRole('button',{name:'刷新状态',exact:true}).click();
  await page.locator('.conversation-bar button:not([disabled])').filter({hasText:'刷新状态'}).waitFor();
  assert('expired crashed run does not permanently lock UI',!await cards.nth(0).getByRole('button',{name:'换一套',exact:true}).isDisabled());
  await cards.nth(0).getByRole('button',{name:'换一套',exact:true}).click();
  await cards.nth(0).locator('.amount').filter({hasText:'112.00'}).waitFor();
  await choose(config.cases.normal,3);
}
assert('three strategy cards',await cards.count()===3);
assert('DEMO label',await cards.nth(2).textContent().then(t=>t.includes('演示销量')));
await page.setViewportSize({width:1440,height:1000});
await page.getByRole('button',{name:'当前方案',exact:true}).click();
await page.screenshot({path:config.output+'/three-strategies-desktop.png'});
await cards.nth(0).getByRole('button',{name:'选择这套',exact:true}).click();
await page.getByRole('button',{name:'读取我的收货地址',exact:true}).click();
await page.getByRole('button',{name:'核对并准备确认',exact:true}).click();
await page.locator('button[data-approve]:not([disabled])').waitFor();
const originalText=await page.locator('.purchase-confirmation').textContent();
await cards.nth(1).getByRole('button',{name:'换一套',exact:true}).click();
await page.locator('button[data-approve]:not([disabled])').waitFor();
assert('unselected replacement retains confirmation',await page.locator('.purchase-confirmation').textContent().then(t=>t.includes('请核对后确认')&&t.includes('验收手机A')));
// 重复点击被前端互斥和后端幂等共同约束；回执故障在真实提交之后注入。
let decisions=0;
await page.route('**/v2/confirmations/*/decision',async route=>{
  decisions++;
  const response=await route.fetch();
  assert('actual decision committed before receipt loss',response.status()===200);
  await route.abort('failed');
});
await page.locator('button[data-approve]:not([disabled])').click();
await page.getByRole('heading',{name:'订单已创建',exact:true}).waitFor();
assert('lost receipt recovered without second decision',decisions===1);
const order=await page.locator('.order-result').textContent();
await page.unroute('**/v2/confirmations/*/decision');
await page.reload();
await page.getByRole('heading',{name:'订单已创建',exact:true}).waitFor();
assert('reload same order',await page.locator('.order-result').textContent()===order);
for(const [key,count] of [['missing',1],['zero',2],['stale',2],['empty',0],['no_solution',0]]){
  await choose(config.cases[key],count);
  assert(key+' card count',await cards.count()===count);
  if(key!=='missing'&&count===2)assert(key+' no popularity',!await page.locator('.plan-option').allTextContents().then(rows=>rows.some(t=>t.includes('演示销量优先'))));
}
if(config.live){
  const previousConversation=await picker.inputValue();
  await page.locator('.conversation-bar').getByRole('button',{name:'新建采购',exact:true}).click();
  await page.waitForFunction(old=>document.querySelector('select[aria-label="采购会话"]')?.value!==old,previousConversation,{timeout:15000});
  await page.locator('textarea#purchase-message:not([disabled])').waitFor();
  const talk=async text=>{
    await page.getByRole('textbox',{name:'采购需求',exact:true}).fill(text);
    const response=page.waitForResponse(r=>r.url().endsWith('/chat')&&r.request().method()==='POST',{timeout:75000});
    await page.getByRole('button',{name:'发送需求',exact:true}).click();
    const received=await response;
    if(received.status()!==200){const failure=await received.json();throw new Error('real model browser HTTP '+received.status()+' '+failure.errorCode);}
    assert('real model browser HTTP success',true);
    const body=await received.json();
    await page.locator('.procurement-content .pending').waitFor({state:'detached'});
    return body;
  };
  const first=await talk('商品总预算500元，要2台手机和1个充电器，生成不同方向的组合并说明依据，不选择、不准备确认。');
  const firstState=[...first.data].reverse().find(x=>x.state?.group)?.state;
  assert('browser natural language quantities',firstState?.task.requirements.items.some(i=>i.productType==='smartphone'&&i.quantity===2)&&firstState.task.requirements.items.some(i=>i.productType==='charger'&&i.quantity===1)&&!firstState.selection);
  const originalRequirements=JSON.stringify(firstState.task.requirements);
  const second=await talk('只把总预算改为400元，原品类、数量和硬条件保持不变，重新生成方案，仍不要选择或准备确认。');
  const secondState=[...second.data].reverse().find(x=>x.state?.group)?.state;
  const preserved=secondState?.task.budget==='400.00'&&JSON.stringify(secondState.task.requirements)===originalRequirements&&!secondState.selection;
  if(!preserved)throw new Error('budget patch state '+JSON.stringify({before:firstState.task.requirements,after:secondState?.task.requirements,budget:secondState?.task.budget}));
  assert('browser model budget patch preserves requirements',preserved);
}
await choose(config.cases.normal,3);
await page.getByRole('heading',{name:'订单已创建',exact:true}).waitFor();
assert('return same order',await page.locator('.order-result').textContent()===order);
await page.keyboard.press('Escape');
await page.emulateMedia({reducedMotion:'reduce'});
await page.setViewportSize({width:390,height:844});
await page.waitForFunction(()=>document.querySelector('.app-shell > .sidebar').getBoundingClientRect().right<=1,undefined,{timeout:5000});
await page.locator('.purchase-confirmation').scrollIntoViewIfNeeded();
assert('mobile no horizontal overflow',await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth));
await page.screenshot({path:config.output+'/three-strategies-mobile.png'});
await page.getByRole('button',{name:'打开功能栏',exact:true}).click();
await page.getByRole('button',{name:'退出登录',exact:true}).click();
await page.getByRole('heading',{name:'把采购需求交给 OrderMate',exact:true}).waitFor();
assert('logout clears cards',await cards.count()===0);
console.log(JSON.stringify({browserChecks:results},null,2));
return {browserChecks:results};
