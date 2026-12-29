const {chromium}=require('playwright');
const {pathToFileURL}=require('node:url');
const path=require('node:path');
(async()=>{
 const directory=process.argv[2];
 const browser=await chromium.launch({channel:'msedge',headless:true});
 const page=await browser.newPage({viewport:{width:736,height:1100}});
 const errors=[];page.on('pageerror',error=>errors.push(error.message));
 await page.goto(pathToFileURL(path.join(directory,'team-menus-review.html')).href);
 const frame=page.frameLocator('iframe');const picker=frame.locator('#team-page');
 const keys=await picker.locator('option').evaluateAll(nodes=>nodes.map(node=>node.value));
 const broken=[];
 for(const key of keys){
  await picker.selectOption(key);
  await frame.locator('#team-slots img').evaluateAll(nodes=>Promise.all(nodes.map(image=>image.complete?Promise.resolve():new Promise(resolve=>{image.onload=resolve;image.onerror=resolve;}))));
  const bad=await frame.locator('#team-slots img').evaluateAll(nodes=>nodes.filter(image=>!image.naturalWidth).map(image=>image.parentElement.getAttribute('aria-label')));
  broken.push(...bad.map(name=>({key,name})));
  const count=await frame.locator('#team-slots > *').count();
  if(![3,9,18,27,36,45,54].includes(count)&&!(key==='invite-chat'&&count===0))throw new Error('Unexpected slot count '+key+': '+count);
  if(await frame.locator('#team-lore .mc-lore-line').evaluateAll(nodes=>nodes.some(node=>!node.textContent.trim())))throw new Error('Blank lore row in '+key);
 }
 await picker.selectOption('guide');
 await frame.getByRole('button',{name:'Team Allies',exact:true}).hover();
 if(!(await frame.locator('#team-lore').innerText()).includes('/team ally accept <team>'))throw new Error('Ally command lore missing');
 await frame.locator('.preview-stage').screenshot({path:path.join(directory,'team-guide-preview.png')});
 await frame.getByRole('button',{name:'Team Allies',exact:true}).click();
 if(await picker.inputValue()!=='allies')throw new Error('Allies navigation failed');
 await frame.getByRole('button',{name:'Aurora',exact:true}).click({button:'right'});
 if(await picker.inputValue()!=='neutral-confirm')throw new Error('Neutral confirmation missing');
 await frame.getByRole('button',{name:'Cancel',exact:true}).click();
 if(await picker.inputValue()!=='allies')throw new Error('Neutral cancel failed');
 for(const key of ['main','members','ranks','patterns','warps-gold']){
  await picker.selectOption(key);
  await frame.locator('.preview-stage').screenshot({path:path.join(directory,'team-'+key+'-preview.png')});
 }
 await picker.selectOption('main');await frame.getByRole('button',{name:'Team Info',exact:true}).hover();
 const info=await frame.locator('#team-lore').innerText();
 if(!info.includes('Name: Strafe')||!info.includes('Prefix: STRF'))throw new Error('Team Info details missing');
 await frame.locator('.preview-stage').screenshot({path:path.join(directory,'team-info-compact-preview.png')});
 await picker.selectOption('members');
 await frame.locator('#team-slots > button').filter({has:frame.locator('img')}).first().hover();
 await frame.locator('#team-slots > *').nth(11).hover();
 const manager=await frame.locator('#team-lore').innerText();
 if(!manager.includes('Promote')||!manager.includes('Demote')||!manager.includes('Kick'))throw new Error('Manager controls missing');
 await frame.locator('.preview-stage').screenshot({path:path.join(directory,'team-member-controls-preview.png')});
 await frame.locator('#team-slots > *').nth(12).hover();
 if((await frame.locator('#team-lore').innerText()).includes('Demote'))throw new Error('Member exposes forbidden demotion');
 await frame.getByRole('button',{name:'Invite Member',exact:true}).click();
 if(await picker.inputValue()!=='invite-chat')throw new Error('Invite must open chat');
 await frame.locator('.preview-stage').screenshot({path:path.join(directory,'team-invite-chat-preview.png')});
 await frame.getByRole('textbox',{name:'Player name',exact:true}).fill('BreezeVik');await frame.getByRole('button',{name:'Send',exact:true}).click();
 if(await picker.inputValue()!=='members'||!(await frame.locator('#team-status').innerText()).includes('BreezeVik')){
  console.log(JSON.stringify({page:await picker.inputValue(),status:await frame.locator('#team-status').innerText(),errors}));
  await browser.close();throw new Error('Chat invite submission failed');
 }
 await frame.getByRole('button',{name:'Invite Member',exact:true}).click();
 await frame.getByRole('textbox',{name:'Player name',exact:true}).fill('cancel');await frame.getByRole('button',{name:'Send',exact:true}).click();
 if(await picker.inputValue()!=='members'||(await frame.locator('#team-status').innerText()).includes('sent'))throw new Error('Chat invite cancel failed');
 await picker.selectOption('main');
 await frame.getByRole('button',{name:'Team Banner',exact:true}).click();
 if(await picker.inputValue()!=='banner')throw new Error('Banner navigation failed');
 await frame.getByRole('button',{name:'Add Pattern',exact:true}).click();
 await frame.getByRole('button',{name:'Creeper',exact:true}).click();
 await frame.getByRole('button',{name:'Blue',exact:true}).click();
 if(await picker.inputValue()!=='banner')throw new Error('Pattern/color selection failed');
 await picker.selectOption('anvil');
 await frame.locator('#team-rename').fill('New Name');
 if(!(await frame.locator('#team-lore').innerText()).includes('New Name')){
  console.log(JSON.stringify({page:await picker.inputValue(),rename:await frame.locator('#team-rename').inputValue(),lore:await frame.locator('#team-lore').innerText(),errors}));
  await browser.close();throw new Error('Anvil rename preview failed');
 }
 let overflow=[];
 for(const width of [736,320]){
  await page.setViewportSize({width,height:1100});
  for(const key of keys){await picker.selectOption(key);if(await frame.locator('body').evaluate(()=>document.documentElement.scrollWidth>document.documentElement.clientWidth))overflow.push({width,key});}
 }
 console.log(JSON.stringify({pages:keys.length,errors,brokenSprites:broken,overflow,navigation:'passed',rename:'passed'}));
 await browser.close();if(errors.length||broken.length||overflow.length)process.exitCode=1;
})().catch(error=>{console.error(error);process.exitCode=1;});
