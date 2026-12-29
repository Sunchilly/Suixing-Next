# 随行·新界面（Suixing-Next）

主线 `Suixing-Key` 的设计重制支线，独立工程、独立版本线、不推主线仓库。

## 来源

- 派生基线：主线 `v5.3.5`（versionCode 326，commit `416aa91`）
- 派生方式：整仓复制 + 分支重命名，历史完整保留
- 分支：
  - `main` —— 新界面线（当前 HEAD，commit `dbff488`）
  - `base-5.3.5` —— 派生基线，仅用于对照与回退
- 远程：已移除 `origin`，本工程独立维护

## 与主线 v5.3.5 的差异

1. 车况页整页重制：背景图与静态车图同处一条滚动链整体上滑，车模居中于光晕中心；六格速览（3×2，图标与标签同行）；混动能耗按电量 / 油量 / 总里程三排。
2. 控车、服务、我的三页按同一套设计语言重写，公共视觉层收敛在 `ui/SxKit.kt`（唯一色板与玻璃卡来源）。
3. 桌面小组件：深色玻璃大卡 4 键（解锁 / 锁车 / 启动 / 寻车），车模右上溢出卡边，深靛蓝底 + 电光薄荷强调色。
4. 全局配色：底 `#050A13`、主文字 `#F2F6FB`、强调 `#6EF2C8`；不可用指令不渲染。

## 构建

```
cd android
gradle --offline :app:assembleDebug
```

## 包名与版本

- 包名 `com.suixing.carctrl`，`namespace` 与 `applicationId` 同步；车况页与小组件使用本地静态车辆图片，不再包含 3D 渲染原生工程。
- 当前正式版本为 `1.0.1`（versionCode 360），此后由本工程独立编号，与主线 5.3.x 无关联。
- 应用内更新已接入本仓库 `update/update.json` 与 GitHub Release 资产（`SxUpdater.LINK_READY = true`）。

## 待定项

- `android/local.properties` 的 `sdk.dir` 指向主线的本地 SDK 目录，换机需重新指向。
- 云端钥匙与设备标识：包名变化后云端绑定、签名校验需真机复核。

