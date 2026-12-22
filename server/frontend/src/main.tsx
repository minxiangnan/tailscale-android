import {useEffect,useState,ReactNode} from 'react'
import {createRoot} from 'react-dom/client'
import {App,Button,ConfigProvider,Form,Input,Table,Modal,Tag,Popconfirm,Space,Empty,Spin,Alert} from 'antd'
import zhCN from 'antd/locale/zh_CN'
import {AppstoreOutlined,MobileOutlined,GiftOutlined,LinkOutlined,SettingOutlined,HistoryOutlined,LogoutOutlined,PlusOutlined,CopyOutlined,CloudServerOutlined,WifiOutlined,SwapOutlined,LockOutlined} from '@ant-design/icons'
import '@fontsource-variable/inter'
import {DeviceDetails, networkLabel, modeLabel, type Device} from './DeviceDetails'
import './style.css'

type Invite={id:number,name:string,expires:number,state:string,code?:string}
type Log={id:number,action:string,target:string,at:number}
type Stats={count:number,online:number,sharing:number,today:number,headscale:boolean,gateway:boolean}
const pages=['总览','设备管理','添加记录','订阅管理','系统设置','操作日志']
const icons=[<AppstoreOutlined/>,<MobileOutlined/>,<GiftOutlined/>,<LinkOutlined/>,<SettingOutlined/>,<HistoryOutlined/>]
const formatTime=(s:number)=>new Date(s*1000).toLocaleString('zh-CN',{hour12:false})
const size=(n:number)=>n<1048576?`${(n/1024).toFixed(1)} KB`:`${(n/1048576).toFixed(1)} MB`
const status:Record<string,string>={pending:'待激活',expired:'已过期',used:'已激活',binding:'绑定中',cancelled:'已作废'}
const Brand=()=> <div className="brand"><span>Ｍ</span>Monite Link</div>
function Dashboard(){
 const {message}=App.useApp()
 const [logged,setLogged]=useState<boolean>()
 const [page,setPage]=useState(0)
 const [devices,setDevices]=useState<Device[]>([])
 const [query,setQuery]=useState('')
 const [noteTarget,setNoteTarget]=useState<Device>()
 const [note,setNote]=useState('')
 const [inspected,setInspected]=useState<string>()
 const [invites,setInvites]=useState<Invite[]>([])
 const [logs,setLogs]=useState<Log[]>([])
 const [stats,setStats]=useState<Stats>()
 const [editing,setEditing]=useState<Device|null>()
 const [inv,setInv]=useState<Invite>()
 const [time,setTime]=useState(Date.now())
 const [busy,setBusy]=useState(false)
 const [error,setError]=useState('')
 const [form]=Form.useForm()
 async function api<T>(path:string,method='GET',payload?:object):Promise<T>{
  const res=await fetch('/api/admin/'+path,{method,headers:{'Content-Type':'application/json','X-Monite':'1'},body:JSON.stringify(payload)})
  if(res.status===401){setLogged(false);setInspected(undefined);setDevices([]);setNoteTarget(undefined);setNote('');setQuery('')}
  if(!res.ok) throw new Error((await res.json().catch(()=>null))?.detail||'请求失败，请重试')
  return res.headers.get('content-type')?.includes('text/plain')?(await res.text() as T):res.json()
 }
 async function refresh(){
   try {
    const summary=await api<Stats>('stats');setStats(summary);setLogged(true)
    if(page===0||page===1)setDevices(await api<Device[]>('devices'))
    if(page===2 || inv)setInvites(await api<Invite[]>('invites'))
    if(page===5)setLogs(await api<Log[]>('logs'))
    setError('')
   }catch(e){setError((e as Error).message)}
 }
 useEffect(()=>{if(logged===false)return;void refresh();const timer=setInterval(refresh,inspected||inv?3000:10000);return()=>clearInterval(timer)},[page,logged,inv,inspected])
 useEffect(()=>{if(!inv)return;const timer=setInterval(()=>setTime(Date.now()),1000);return()=>clearInterval(timer)},[inv])
 async function run(action:()=>Promise<unknown>){
  setBusy(true)
  try{await action();await refresh()}catch(e){message.error((e as Error).message)}finally{setBusy(false)}
 }
 async function copy(text:string){await navigator.clipboard.writeText(text);message.success('已复制')}
 if(logged===undefined)return <div className="center">{error?<Alert type="error" message={error} action={<Button onClick={refresh}>重试</Button>}/>:<Spin/>}</div>
 if(!logged)return <div className="center"><section className="login"><Brand/><h1>登录管理台</h1>
 <Form layout="vertical" onFinish={v=>run(()=>api('login','POST',v))} size="large">
 <Form.Item label="管理员密码" name="password" rules={[{required:true}]}><Input.Password autoComplete="current-password"/></Form.Item>
 <Form.Item label="动态验证码" name="code" rules={[{pattern:/^\d{6}$/,required:true}]}><Input inputMode="numeric" maxLength={6} autoComplete="one-time-code" placeholder="输入验证器中的 6 位数字"/></Form.Item>
 <Button type="primary" htmlType="submit" block loading={busy}>登录</Button></Form></section></div>
 function edit(d:Device|null){form.setFieldsValue({name:d?.name||'', code:''});setEditing(d)}
 const keyword=query.trim().toLowerCase()
 const filtered=devices.filter(device=>
   device.number?.toLowerCase().includes(keyword.replace(/\s/g,'')) ||
   [device.name,device.note].some(value=>value?.toLowerCase().includes(keyword))
 )
 const list=<section>
 <header><h2 style={{margin:0}}>设备列表</h2>
 <Input allowClear style={{width:'min(65%, 320px)'}} placeholder="搜索设备码、名称或备注" aria-label="搜索设备" value={query} onChange={e=>setQuery(e.target.value)}/></header>
 <Table<Device> rowKey="id" dataSource={filtered} scroll={{x:1080}} locale={{emptyText:<Empty description={keyword?'没有匹配的设备':'等待手机激活'}/>}} columns={[
 {title:'设备名称 / 设备码',fixed:'left',width:155,render:(_,d)=><><Button type="link" style={{padding:0,maxWidth:'100%'}} onClick={()=>setInspected(d.id)}>{d.name}</Button><small style={{fontVariantNumeric:'tabular-nums'}}>{d.number||'—'}</small></>},
 {title:'后台备注',width:185,ellipsis:true,render:(_,d)=><Button type="link" style={{padding:0,maxWidth:'100%'}} title={d.note} onClick={()=>{setNoteTarget(d);setNote(d.note||'')}}><span style={{overflow:'hidden',textOverflow:'ellipsis'}}>{d.note||'添加备注'}</span></Button>},
 {title:'共享网络',render:(_,d)=><>{networkLabel(d)}<small>{modeLabel(d)}</small></>},
 {title:'状态',render:(_,d)=>d.state==='disabled'?<Tag>已暂停</Tag>:d.sharing?<Tag color="green">共享中</Tag>:d.online?<Tag color="blue">在线</Tag>:<Tag>离线</Tag>},
 {title:'今日流量',render:(_,d)=>size(d.today)},
 {title:'操作',render:(_,d)=><Space>
 <Button size="small" type="link" onClick={()=>setInspected(d.id)}>实时详情</Button>
 <Button size="small" type="text" onClick={()=>edit(d)}>改名</Button>
 <Button size="small" type="text" disabled={d.state!=='enabled'} onClick={()=>run(async()=>copy(await api<string>(`devices/${d.id}/yaml`)))}>复制 YAML</Button>
 <Popconfirm title={d.state==='enabled'?'暂停会断开现有连接，恢复后请更新订阅':'恢复此手机的访问权限？'} onConfirm={()=>run(()=>api(`devices/${d.id}/${d.state==='enabled'?'disable':'enable'}`,'POST'))}><Button size="small" type="text">{d.state==='enabled'?'暂停':'恢复'}</Button></Popconfirm>
 <Popconfirm title="撤销后需在手机解绑并重新添加，确认撤销？" onConfirm={()=>run(()=>api(`devices/${d.id}`,'DELETE'))}><Button size="small" type="text" danger>撤销</Button></Popconfirm></Space>} ]}/></section>
 const metrics:[string,string|number,ReactNode][]=[['设备总数',stats?.count??0,<MobileOutlined/>],['在线设备',stats?.online??0,<CloudServerOutlined/>],['正在共享',stats?.sharing??0,<WifiOutlined/>],['今日流量',size(stats?.today||0),<SwapOutlined/>]]
 const seconds=inv?Math.max(0,inv.expires-Math.floor(time/1000)):0
 const current=invites.find(i=>i.id===inv?.id)
 return <div className="layout"><aside><Brand/><nav>{pages.map((title,i)=><button key={title} className={page===i?'selected':''} onClick={()=>setPage(i)}>{icons[i]}{title}</button>)}</nav>
 <button className="logout" onClick={()=>run(()=>api('logout','POST'))}><LogoutOutlined/>退出登录</button></aside>
 <main><header><h1>{pages[page]}</h1><Button type="primary" size="large" icon={<PlusOutlined/>} onClick={()=>edit(null)}>添加设备</Button></header>
 {error&&<Alert message={error} type="error"/>}
 {page===0&&<><div className="metrics">{metrics.map(([k,v,icon])=><section key={k}>{icon}{k}<b>{v}</b></section>)}</div>
 <div className="health">首尔 · ts.monite.top <Tag color={stats?.headscale?'green':'red'}>Headscale {stats?.headscale?'正常':'异常'}</Tag><Tag color={stats?.gateway?'green':'red'}>网关 {stats?.gateway?'正常':'离线'}</Tag></div></>}
 {page<=1&&list}
 {page===2&&<section><Table<Invite> dataSource={invites} rowKey="id" scroll={{x:500}} columns={[{title:'设备名称',dataIndex:'name'},{title:'有效期至',render:(_,v)=>formatTime(v.expires)},{title:'状态',render:(_,v)=>status[v.state]},{title:'操作',render:(_,v)=>v.state==='pending'&&<Button onClick={()=>run(()=>api(`invites/${v.id}`,'DELETE'))}>作废</Button>}]}/></section>}
 {page===3&&<section><h2>Clash / Mihomo</h2><p>将订阅地址导入 Clash。需要使用手机网络的应用可连接本地代理 127.0.0.1:17890。</p><Space wrap><Button type="primary" icon={<CopyOutlined/>} onClick={()=>run(async()=>copy((await api<{url:string}>('subscription')).url))}>复制订阅地址</Button>
 <Popconfirm title="全部节点凭据和旧订阅将失效，确认重置？" onConfirm={()=>run(()=>api('subscription/reset','POST').then(()=>message.success('请复制新地址并重新导入')))}><Button danger>重置订阅</Button></Popconfirm></Space></section>}
 {page===4&&<section><h2><LockOutlined/> 登录安全</h2><p>已启用验证器动态验证码 · 登录有效期 8 小时</p><Form layout="vertical" style={{maxWidth:400}} onFinish={v=>run(()=>api('password','POST',v))}><Form.Item label="当前密码" name="current" rules={[{required:true}]}><Input.Password/></Form.Item><Form.Item label="新密码" name="password" rules={[{required:true,min:12}]}><Input.Password/></Form.Item><Button type="primary" htmlType="submit">更新密码并退出</Button></Form></section>}
 {page===5&&<section><Table<Log> rowKey="id" scroll={{x:480}} dataSource={logs} columns={[{title:'时间',render:(_,v)=>formatTime(v.at)},{title:'操作',dataIndex:'action'},{title:'对象',dataIndex:'target'}]}/></section>}
 </main>
 <Modal title={`设备备注 · ${noteTarget?.number||''}`} open={!!noteTarget}
   onCancel={()=>setNoteTarget(undefined)} confirmLoading={busy} okText="保存"
   onOk={()=>run(async()=>{
     if(!noteTarget)return
     await api(`devices/${noteTarget.id}/note`,'PUT',{note})
     setNoteTarget(undefined)
     message.success('备注已保存')
   })}>
   <Input.TextArea value={note} onChange={e=>setNote(e.target.value)} rows={3} maxLength={200} showCount
     aria-label="设备备注" placeholder="仅管理台可见，清空后保存可删除备注"/>
 </Modal>
 <DeviceDetails device={devices.find(d=>d.id===inspected)} busy={busy} stale={!!error}
   close={()=>setInspected(undefined)}
   select={(id,mode)=>run(async()=>{
     await api(`devices/${id}/network`,'POST',{mode})
     message.success('网络模式已设置')
   })}/>
 <Modal title={editing?'修改名称':'添加设备'} open={editing!==undefined} onCancel={()=>setEditing(undefined)} okText={editing?'保存':'添加设备'} confirmLoading={busy} onOk={()=>form.submit()}>
 <Form form={form} layout="vertical" onFinish={v=>run(async()=>{if(editing)await api(`devices/${editing.id}`,'PATCH',v);else {const i=await api<Invite>('invites','POST',v);setTime(Date.now());setInv({...i,name:v.name,code:v.code})}setEditing(undefined)})}>
 {!editing && <Form.Item name="code" label="手机首页的设备码" preserve={false}
    normalize={(value:string)=>value.replace(/\s/g,'').toUpperCase()}
    rules={[{required:true,pattern:/^[A-F0-9]{12}$/,message:'请输入设备码中的 12 位数字或字母 A–F'}]}>
   <Input autoComplete="off" placeholder="支持粘贴带空格的设备码"/>
 </Form.Item>}
 <Form.Item label="设备名称" name="name" rules={[{required:true,pattern:/^[\p{L}\p{N}_.-]{1,40}$/u,message:'请使用 1 到 40 个文字、数字或 _ . -'}]}><Input placeholder="例如 尼日利亚-MTN-01"/></Form.Item></Form></Modal>
 <Modal open={!!inv} title={inv?.name} footer={null} onCancel={()=>setInv(undefined)}>
   <div className="code">
     <strong style={{fontSize:22,letterSpacing:1}}>{inv?.code?.match(/.{4}/g)?.join(' ')}</strong>
     <p>{current && current.state!=='pending' ? status[current.state] : seconds
          ? `请在手机上点「开始共享」 · 剩余 ${seconds} 秒`
          : '添加已过期，请重新添加设备码'}</p>
   </div>
 </Modal></div>
}
createRoot(document.getElementById('root')!).render(<ConfigProvider locale={zhCN} theme={{token:{colorPrimary:'#08786e',borderRadius:9,fontFamily:'Inter Variable, PingFang SC, sans-serif'}}}><App><Dashboard/></App></ConfigProvider>)
