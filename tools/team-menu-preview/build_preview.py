"""Combine captured Bukkit menu metadata with vanilla sprites into the inline preview."""
import copy
import json
import re
import sys
from pathlib import Path

target=Path(sys.argv[1])
assets=json.loads((target/'team-menu-assets.json').read_text())
pages=json.loads((target/'team-menu-pages.json').read_text())
messages=json.loads(Path('build/reports/team-menu-battle-messages.json').read_text(encoding='utf-8'))


def text(value,color=None):
    result={'text':value}
    if color: result['color']=color
    return result


def mini(value,variables):
    for key,replacement in variables.items(): value=value.replace('%'+key+'%',str(replacement))
    # The live formatter resolves legacy colors embedded in team names too.
    value=re.sub(r'§[0-9a-fklmnor]|&[0-9a-fklmnor]','',value)
    parts=[]; color='gray'; bold=False
    for token in re.split(r'(<[^>]+>)',value):
        if token.startswith('<'):
            tag=token[1:-1]
            if tag=='reset': color='white';bold=False
            elif tag=='bold': bold=True
            elif tag=='/bold': bold=False
            elif tag in ['gray','white','green','red','yellow','gold','aqua','dark_gray','dark_aqua','light_purple'] or tag.startswith('#'): color=tag
        elif token:
            parts.append({'text':token,'color':color,'bold':bold})
    return {'text':'','extra':parts}


def plain(value): return value.get('text','')+''.join(plain(child) for child in value.get('extra',[]))


def styled(material,name,body):
    body=[line for line in body if plain(line).strip()]
    actions=[line for line in body if 'click' in plain(line).lower()]
    lines=[line for line in body if line not in actions]
    bar=text('▬▬▬▬▬▬▬▬▬▬','#6fe7ff')
    lore=[]
    if body:
        lore=[bar]+[{'text':'▸ ','color':'#6fe7ff','extra':[line]} for line in lines]+([bar] if lines else [])
        lore += [{'text':'➜ ','color':'#6fe7ff','extra':[line]} for line in actions]
    return {'material':material,'name':name,'lore':lore,'patterns':[]}


def configured(material,name,lore,variables):
    return styled(material,mini(messages[name],variables),[mini(line,variables) for line in messages[lore]])


def button(material,name,*lore): return styled(material,text(name,'#6fe7ff'),[text(line,'white') for line in lore])


variables={'team':'Strafe','prefix':'STRF','owner':'Cerberooz','members':3,'limit':6,'online':3,'points':1240,'rank':'#1','wins':15,'losses':7,'minimum':2,'page':1,'pages':1,'their_online':3,'your_online':3,'size':3}
slots={str(slot):button('green_stained_glass_pane',' ') for slot in range(54) if slot<9 or slot>=45 or slot%9 in (0,8)}
slots['4']=configured('white_banner','owner-name','owner-lore',variables)
slots['22']=configured('gray_dye','no-requests-name','no-requests-lore',variables)
slots['45']=configured('book','team-history-name','team-history-lore',variables)
slots['49']=configured('diamond_sword','ranked-name','ranked-lore',variables)
slots['48']=button('arrow','Previous (No Page)');slots['50']=button('arrow','Next (No Page)');slots['53']=button('barrier','Back','Return to Team')
pages['battles']={'title':text('Team Battles'),'size':54,'slots':slots}
request=copy.deepcopy(pages['battles']); request['slots'].pop('22')
opponent={**variables,'team':'Aurora','owner':'Teammate','points':1180,'rank':'#2'}
request['slots']['11']=configured('light_blue_banner','request-name','request-lore',opponent)
pages['battle-requests']=request
pages['request-confirm']={'title':mini(messages['request-title'],variables),'size':27,'slots':{
    '11':configured('red_concrete','request-decline-name','request-decline-lore',variables),
    '13':configured('light_blue_banner','request-name','request-info-lore',opponent),
    '15':configured('lime_concrete','request-accept-name','request-accept-lore',variables),
    '26':button('barrier','Back')}}
pages['opponent-roster']={'title':text('Aurora Roster'),'size':54,'slots':{
    **{str(index):button('player_head','Fighter '+str(index+1),'Role: '+('Owner' if index==0 else 'Member'),'Status: Online') for index in range(10)},
    '53':button('barrier','Back')}}
history={str(slot):button('light_blue_stained_glass_pane',' ') for slot in range(54) if slot<9 or slot>=45 or slot%9 in (0,8)}
history['11']=configured('lime_dye','history-name-win','history-lore',{**variables,'opponent':'Aurora','type':'Ranked','points':'+18','duration':'05:10','date':'20 Nov 2026'})
history.update({'45':button('arrow','Previous Page'),'49':button('barrier','Back'),'53':button('arrow','Next Page')})
pages['battle-history']={'title':mini(messages['history-title'],variables),'size':54,'slots':history}
for key,title in [('roster-draft','roster-draft-title'),('roster-selection','roster-select-title')]:
    roster={str(slot):button('purple_stained_glass_pane',' ') for slot in range(54) if slot<9 or slot>=45 or slot%9 in (0,8)}
    roster.update({str(slot):button('gray_stained_glass_pane',' ') for slot in range(27,36)})
    roster['4']=button('lime_stained_glass_pane',re.sub('<[^>]+>','',messages['roster-available-title']))
    roster['31']=button('gray_stained_glass_pane',re.sub('<[^>]+>','',messages['roster-bench-title']))
    roster['10']=button('player_head','Cerberooz','Click to bench')
    roster['11']=button('player_head','Teammate','Click to bench')
    roster['37']=button('player_head','Teammate','Click to select')
    roster['45']=configured('barrier','roster-cancel-name','roster-cancel-lore',variables)
    roster['49']=configured('lime_concrete','roster-confirm-name','roster-confirm-draft-lore' if key=='roster-draft' else 'roster-confirm-lore',{**variables,'active':2,'selected':2,'required':2})
    roster['53']=configured('book','roster-count-name','roster-count-lore',{'active':2,'benched':1})
    pages[key]={'title':mini(messages[title],variables),'size':54,'slots':roster}
pages['anvil']={'title':text('Team Name'),'kind':'anvil','size':3,'slots':{
    '0':{'material':'paper','name':text('Strafe','white'),'lore':[],'patterns':[]},
    '2':{'material':'paper','name':text('Strafe','white'),'lore':[],'patterns':[]}}}
pages['invite-chat']={'title':text('Invite Member'),'kind':'chat','size':0,'slots':{},
    'prompt':json.loads(Path('build/reports/team-menu-invite-prompt.json').read_text(encoding='utf-8'))}
for index,rank in enumerate(['copper','iron','gold','diamond','netherite']):
    pages['echest-'+rank]={'title':text('Team Enderchest'),'kind':'echest','size':(index+1)*9,'slots':{}}

labels={
    'main':'Team','guide':'Team Guide','allies':'Allies','neutral-confirm':'Remove Ally · confirmation',
    'banner':'Banner Editor','wool':'Banner · base color','patterns':'Banner · patterns','dyes':'Banner · pattern color',
    'ranks':'Team Ranks','upgrade-confirm':'Rank Purchase · confirmation','warps-copper':'Warps · Copper',
    'warps-gold':'Warps · Gold','warp-confirm':'Remove Warp · confirmation','info':'Team Info',
    'members':'Members · owner','members-manager':'Members · manager','members-member':'Members · member',
    'invite-chat':'Invite Member · chat','kick-confirm':'Kick Member · confirmation','owner-confirm':'Ownership · confirmation',
    'leave-confirm':'Leave Team · confirmation','battles':'Team Battles','battle-requests':'Battle Requests',
    'request-confirm':'Battle Request · confirmation','opponent-roster':'Opponent Roster','battle-history':'Battle History',
    'roster-draft':'Choose Battle Roster','roster-selection':'Confirm Match Roster','anvil':'Anvil Text Input','no-team':'Teams · no team',
    'invitations':'Invitations',**{'echest-'+rank:'Enderchest · '+rank.title() for rank in ['copper','iron','gold','diamond','netherite']}}

template=Path(__file__).with_name('team-menus.template.html').read_text(encoding='utf-8')
output=template.replace('__ASSETS__',json.dumps(assets,separators=(',',':'))).replace('__PAGES__',json.dumps(pages,separators=(',',':'))).replace('__LABELS__',json.dumps(labels,separators=(',',':')))
assert len(output.encode())<1_000_000, 'Inline preview exceeds size budget'
assert set(labels)==set(pages)
for page in pages.values():
    for item in page['slots'].values(): assert item.get('sprite',item['material']) in assets
destination=target/'team-menus.html';destination.write_text(output,encoding='utf-8')
print(f'{destination}: {len(pages)} pages, {len(assets)} vanilla sprites, {len(output.encode())} bytes')
