# Monite Link

## 首次使用

首尔部署目录为 `/opt/monite-link/deploy`。将 `ts.monite.top` 的 A 记录直接解析到 `43.166.23.83`。腾讯云轻量服务器的入站规则需允许 TCP 80、9443、9444 和 UDP 3478。Caddy 使用 80 进行证书签发和续期，9443 提供管理台、配对、控制与 DERP 服务，9444 提供节点入口，3478 用于 STUN。

1. 在公网执行 `curl -fsS https://ts.monite.top:9443/health`，预期 `{"status":"pass"}`。确认证书有效后再添加设备。
2. 从 Mac 的 `~/Documents/Monite-Link/private/initial-login.txt` 读取初始密码和 TOTP 密钥，使用验证器手动导入 TOTP 密钥。登录 [管理台](https://ts.monite.top:9443/admin/)，在系统设置修改密码。每个动态码只用一次。首次初始化后将凭据移入安全保管位置。
3. 安装 `Monite-Link-release.apk`，打开首页查看 12 位本机设备码。设备码由 Android ID 加盐哈希派生，清空应用数据、卸载重装后保持不变，恢复出厂设置或换机才会变化；取不到 Android ID 时退回使用本次安装的 Android Keystore 公钥指纹。服务端按设备码识别设备，重装后新的安装密钥会接管原设备记录，保留名称、备注、节点凭据和原内网 IPv4/IPv6。手机点「开始共享」后直接入网，不需要管理台预先登记。管理台点「添加设备」可提前为设备码命名，登记后五分钟内激活沿用该名称，超时或取消都不阻断入网。清空应用数据或重装会生成新的设备码和新的内网节点，旧设备可在管理台撤销。
4. 手机端查看流量说明，选择网络模式，点「开始共享」并授权通知和系统 VPN。自动模式优先 Wi-Fi，Wi-Fi 断开后可能消耗蜂窝流量。仅蜂窝或仅 Wi-Fi 模式会等待指定网络。切换可能打断正在进行的请求。应用和通知均有停止入口。重启后手动开启。激活后可按设备码搜索手机并添加仅管理台可见的备注。
5. 在「订阅管理」复制地址导入 Mihomo，手动选择设备。使用专用订阅时将所需应用的 HTTP/SOCKS 代理指向 `127.0.0.1:17890`，确认客户端实际监听端口。单个 YAML 片段放入已有配置的 `proxies` 列表。入口限公网 TCP 80 和 443，域名由首尔网关解析。统计数字为转发有效载荷，运营商计费可能更高。
6. 暂停、撤销或重置订阅会使对应的旧凭据失效。恢复后更新订阅。撤销后需在手机端解除绑定，再使用新设备码添加。

## 实时状态和远程切换

管理台进入「设备管理」→「实时详情」，可查看当前共享网络、出口连接状态和上次更新时间，并直接设置「自动切换」「仅 Wi-Fi」「仅蜂窝」，不需要手机端授权。模式保存在服务端，手机重新上线后自动生效。选择「仅蜂窝」时，手机可保持 Wi-Fi 开启，共享通道走移动网络。详情页还会显示手机型号、系统版本、电量、充电状态、可用内存与存储，以及 Android 已验证的可用网络。蜂窝网络显示「未检测到」时，Android 可能已在 Wi-Fi 连接期间休眠移动数据。首尔状态请求耗时包含取挑战码和提交签名报告两次 HTTPS 请求，适合观察当前网络的变化。

手机在完成一次状态上报后约 5 秒再上报，详情页每 3 秒刷新。等待指定网络期间，手机可通过其他可用网络收发少量管理数据。切换会断开现有共享连接，待手机应用新模式及网关重新就绪后再使用。停止共享不会清除后台设置的网络模式。实时报告在服务端内存中有效 25 秒，后台设置的网络模式保存在数据库中。

## 从仓库构建

使用 JDK 25、Android SDK 37、NDK 28.2.13676358、Node 24 和项目 Go 工具链。以下命令从仓库根目录依次执行。

```sh
make libtailscale GOMOBILE_TARGET=android/arm64,android/arm
(cd android && ./gradlew assembleMonite testDebugUnitTest)
sh server/deploy/scripts/sign-apk.sh
npm --prefix server/frontend ci
npm --prefix server/frontend run build
GOOS=linux GOARCH=amd64 CGO_ENABLED=0 ./tool/go build -o server/gateway/gateway ./server/gateway
./tool/go test ./server/gateway
(cd server/backend && uv run --with-requirements requirements.txt --with pytest python -m pytest -q)
```

Mac 的 `~/Documents/Monite-Link/private/link.p12` 与 `store.pass` 用于后续升级签名。请单独加密备份。部署时把 `server` 下的 `backend`、`gateway`、`frontend/dist` 和 `deploy` 放入服务器 `/opt/monite-link/`。保留服务器的 `deploy/data` 和 `deploy/secrets`。首次启动在服务器部署目录执行以下命令。

```sh
docker compose up -d headscale edge
sh scripts/bootstrap.sh
docker compose up -d --build backend gateway
docker compose ps
docker compose exec -T edge wget -qO- http://headscale:8080/health
```

管理台凭据首次生成在 `data/api/initial-login.txt`。Headscale 管理密钥默认有效期 365 天，到期前通过 `headscale apikeys create` 生成新密钥，将其写到 `secrets/headscale` 后重启后台并验证健康状态。后台使用单进程保存会话、限流和短期挑战，重启后重新登录。

## 备份与恢复

维护窗口中执行 `sh scripts/backup.sh`。脚本短暂停止本项目的网关、API 和 Headscale，生成 `backups/` 中的受限归档并重启服务。归档包含敏感数据，应加密离机保管。恢复前另存当前数据，停掉该 Compose 项目，在空白的 `deploy` 目录解压对应归档，配合匹配版本的服务代码、网关程序和前端构建产物执行 `docker compose up -d --build`。Caddy 将使用已有的 `data/caddy` 或重新申请证书。核对恢复时间点之后的设备撤销记录，必要时重置订阅。

## 联调验收

用两台已授权手机分别注册，在管理台核对网络和共享状态。分别请求受控测试站点，检查出口与所选手机一致。切换网络、拔掉可用网络、手动停止、撤销设备，再用旧配置测试，核对旧连接中断且另一台手机仍可用。另测仅可用 DERP 的环境。公网证书、真机 VPN 和实际出口路径需单独验证。
