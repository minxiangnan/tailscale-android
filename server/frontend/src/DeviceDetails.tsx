import { Alert, Descriptions, Drawer, Segmented, Space, Tag } from 'antd'

const modes = { AUTO: '自动切换', WIFI: '仅 Wi-Fi', MOBILE: '仅蜂窝' } as const
export type Mode = keyof typeof modes

type Diagnostics = {
  model: string
  android: string
  version: string
  battery: number | null
  charging: boolean | null
  free_bytes: number
  memory_bytes: number
  wifi: boolean
  mobile: boolean
  request_ms: number | null
}

type LiveStatus = {
  mode: Mode
  transport: 'WIFI' | 'MOBILE' | null
  grant: string | null
  requested: Mode | null
  at: number
  waiting: boolean
  info: Diagnostics | null
}

export type Device = {
  id: string
  name: string
  number: string | null
  note: string
  ip: string
  network: string
  network_mode: Mode
  online: boolean
  sharing: boolean
  today: number
  total: number
  state: string
  last_seen: number
  live: LiveStatus | null
}

export function networkLabel(device: Device) {
  if (!device.online) return '离线'
  const live = device.live
  if (!live) return device.network || '等待上报'
  if (live.waiting) return '等待指定网络'
  if (live.transport === 'WIFI') return 'Wi-Fi'
  if (live.transport === 'MOBILE') {
    return device.network.startsWith('Cellular') ? device.network.replace(/^Cellular/, '蜂窝') : '蜂窝'
  }
  return '正在连接'
}

export function modeLabel(device: Device) {
  if (!device.online) return ''
  const live = device.live
  if (live?.requested && live.requested !== live.mode) return `正在切换到${modes[live.requested]}`
  return modes[device.network_mode]
}

function capacity(bytes: number) {
  return `${(bytes / 1024 ** 3).toFixed(1)} GiB`
}

type Props = {
  device?: Device
  busy: boolean
  stale: boolean
  close: () => void
  select: (id: string, mode: Mode) => void
}

export function DeviceDetails({ device, busy, stale, close, select }: Props) {
  const live = device?.live
  const info = live?.info
  const at = live?.at ?? device?.last_seen
  const pending = live?.requested && live.requested !== live.mode ? live.requested : null
  const locked = !device || busy || stale || device.state !== 'enabled'
  return (
    <Drawer title={device?.name} open={!!device} onClose={close} width={520}>
      {device && (
        <Space direction="vertical" size={20} style={{ width: '100%' }}>
          <div className="detail-status">
            <Tag color={stale ? 'orange' : device.sharing ? 'green' : device.online ? 'blue' : 'default'}>
              {stale ? '更新失败' : device.sharing ? '出口可用' : device.online ? '等待出口连接' : '离线'}
            </Tag>
            <span>{at ? `上次更新 ${new Date(at * 1000).toLocaleString('zh-CN')}` : '等待首次上报'}</span>
          </div>
          <section className="mode-card">
            <h3>共享网络</h3>
            <p className="mode-hint">后台直接切换，手机按所选网络转发共享流量。Wi-Fi 可保持开启，选择「仅蜂窝」后共享通道走移动网络。</p>
            <Segmented
              block
              value={device.network_mode}
              disabled={locked}
              options={(Object.keys(modes) as Mode[]).map((mode) => ({ label: modes[mode], value: mode }))}
              onChange={(value) => select(device.id, value as Mode)}
            />
            <dl className="mode-state">
              <div>
                <dt>当前出口</dt>
                <dd>{networkLabel(device)}</dd>
              </div>
              <div>
                <dt>手机已应用</dt>
                <dd>{live ? modes[live.mode] : '—'}</dd>
              </div>
            </dl>
            {pending && <p className="mode-pending">手机正在切换到「{modes[pending]}」</p>}
            {live?.waiting && <p className="mode-pending">手机正在等待指定网络恢复，可改回自动切换。</p>}
            {!device.online && <p className="mode-pending">手机离线，模式会在重新上线后自动生效。</p>}
          </section>
          <Descriptions title="连接信息" column={1} size="small" bordered>
            <Descriptions.Item label="设备码">{device.number || '—'}</Descriptions.Item>
            <Descriptions.Item label="后台备注">{device.note || '—'}</Descriptions.Item>
            <Descriptions.Item label="内网地址">{device.ip}</Descriptions.Item>
            <Descriptions.Item label="累计共享流量">{(device.total / 1048576).toFixed(1)} MB</Descriptions.Item>
          </Descriptions>
          {info ? (
            <Descriptions title="手机状态" column={1} size="small" bordered>
              <Descriptions.Item label="设备型号">{info.model}</Descriptions.Item>
              <Descriptions.Item label="系统">Android {info.android}</Descriptions.Item>
              <Descriptions.Item label="Monite Link">{info.version}</Descriptions.Item>
              <Descriptions.Item label="电量">
                {info.battery == null ? '未知' : `${info.battery}%`}
                {info.charging == null ? '' : info.charging ? ' · 充电中' : ' · 未充电'}
              </Descriptions.Item>
              <Descriptions.Item label="可用内存">{capacity(info.memory_bytes)}</Descriptions.Item>
              <Descriptions.Item label="可用存储">{capacity(info.free_bytes)}</Descriptions.Item>
              <Descriptions.Item label="Wi-Fi">{info.wifi ? '已验证可用' : '未检测到'}</Descriptions.Item>
              <Descriptions.Item label="蜂窝网络">{info.mobile ? '已验证可用' : '未检测到'}</Descriptions.Item>
              <Descriptions.Item label="状态请求耗时">
                {info.request_ms != null ? `${info.request_ms} ms` : '—'}
              </Descriptions.Item>
            </Descriptions>
          ) : (
            <Alert message="等待手机上报设备状态" />
          )}
        </Space>
      )}
    </Drawer>
  )
}
