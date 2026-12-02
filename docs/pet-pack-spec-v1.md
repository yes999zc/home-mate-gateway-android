# Home Mate「小瑞」像素小精灵 · 跨端皮肤包协议 (Pet Pack Spec v1)

本文档定义 Home Mate 官方像素小精灵 **「小瑞」（Xiao Rui）** 的跨端像素资产包格式、单焦点视觉规范、状态裁决契约与分阶段演进边界。Android 客户端、未来桌面端（`home-mate-gateway-desktop`）以及 Web 控制台均共享同一套 `Pet Pack Spec v1` 资产包与状态契约。

---

## 1. 产品定位与多端复用架构

| 维度 | 约定 |
| :--- | :--- |
| **官方形象** | **「小瑞」暖灯星核小精灵**：3/4 侧身微朝右，珍珠白 (`#F7F8FB`) + 银灰阴影 + 暖钨丝琥珀金 4×4 心核 (`#E5A952`) + 1px 极细光环，深色 OLED 与浅色白天双主题均清晰锐利 |
| **Android 端** | 集成于 `home-mate-gateway-android` 的独立解耦子包 `homes.mymate.gateway.pet`，复用同一 `PetSpriteView` 呈现于语音主页、StandBy 床头待机与系统桌面悬浮窗 |
| **Desktop 端（规划）** | 独立桌面客户端仓（macOS / Windows / Linux），通过 Northbound v2 接入 `hm-core`，零改造复用 `pet/<skin_id>/` 资产包（`image-rendering: pixelated`） |
| **Core / Web（规划）** | 二期（B 阶段）由 `hm-core` 通过 Northbound v2 下发轻量 `pet_event` JSON 指令（对应 `PetDirective`），统一驱动跨端情绪、主动提醒与互动 |
| **APK 分包策略** | `slim` APK **完全不包含** `assets/pet/`（运行期自检 `assets/pet/default/manifest.json` 不存在则隐藏全部小瑞入口，0 字节增量）；`full-arm64` 与 `universal` 由 `tools/build_apk.sh` 第 `[5/6]` 步注入 `app/src/pet/assets/pet` |

---

## 2. 目录结构契约

```text
pet/<skin_id>/
├── manifest.json
└── sprites/
    ├── idle.png       # 横向条带精灵表：(frame_width * frames) x frame_height，RGBA 透明底
    ├── listening.png
    ├── thinking.png
    ├── speaking.png
    ├── music.png
    ├── sleep.png
    ├── drag.png
    └── peek.png
```

- 仓库内默认皮肤源码目录：`app/src/pet/assets/pet/default/`
- 可复现生成脚本：`tools/generate_pet_assets.py`（纯 Python + Pillow，严格整数像素网格，可一键重建与扩展动作）

---

## 3. `manifest.json` 字段规范 (`spec_version: 1`)

```json
{
  "spec_version": 1,
  "id": "xiaorui-lumen-default",
  "name_zh": "小瑞 · 暖灯星灵",
  "name_en": "Xiao Rui · Lumen Sprite",
  "frame_width": 48,
  "frame_height": 48,
  "pixel_art": true,
  "core_anchor": [26, 32],
  "core_glow_color": "#E5A952",
  "states": {
    "idle": {
      "sprite": "sprites/idle.png",
      "frames": 6,
      "fps": 5,
      "loop": true,
      "focus": "core",
      "audio_reactive": "none",
      "mirror_on_left_edge": false
    }
  },
  "reserved_b_states": [
    "happy", "curious", "surprised", "pat", "poke", "remind"
  ]
}
```

### 字段说明
- `spec_version` *(int, required)*：固定为 `1`。
- `id` *(string, required)*：皮肤唯一标识。
- `name_zh` / `name_en` *(string)*：双语显示名称。
- `frame_width` / `frame_height` *(int, required, > 0)*：单帧逻辑像素尺寸（官方默认 `48` × `48`）。
- `pixel_art` *(bool, default `true`)*：渲染端强制最近邻缩放：
  - Android: `Paint.setFilterBitmap(false)` + `Paint.setAntiAlias(false)`
  - Web / Desktop: `image-rendering: pixelated`
- `core_anchor` *(`[x, y]`)*：胸口暖金心核在单帧网格中的中心坐标，渲染层仅在 `audio_reactive` 非 `"none"` 时于该锚点叠加实时音频脉动光晕。
- `core_glow_color` *(hex string)*：心核光晕主色（默认 `"#E5A952"`）。
- `states` *(object, required, 必须包含 `idle`)*：
  - `sprite`：相对于皮肤包根目录的 PNG 精灵表路径（禁止 `..` 路径穿越或绝对路径）。
  - `frames` *(int >= 1)*：横向等宽帧数。
  - `fps` *(number > 0)*：帧率。
  - `loop` *(bool)*：是否循环播放。
  - `focus`：单焦点分工声明：`"core"` | `"halo"` | `"music"` | `"none"`。
  - `audio_reactive`：实时音频驱动类型：`"none"` | `"voice"`（`speaking`）| `"bass"`（`music`）。
  - `mirror_on_left_edge` *(bool)*：贴左边缘时是否水平镜像（`peek` 为 `true`，保证小瑞始终朝向屏幕内侧）。
- `reserved_b_states` *(string[])*：为二期伴侣型桌宠预留的动作槽位；当前皮肤未提供对应精灵表时，`remind` 回退到 `speaking`（或 `idle`），其余自动回退到 `idle`。

---

## 4. 单焦点视觉原则（8 态矩阵）

| 状态 | 视觉焦点 | 表现细则 | 实时音频反应 |
| :--- | :--- | :--- | :--- |
| `idle` | `core` | 轻盈呼吸漂浮、自然眨眼、暖金小心核稳定微亮 | `none` |
| `listening` | `halo` | 冰蓝光环亮起 + 两侧像素声波；胸口核心静默压暗 | `none` |
| `thinking` | `halo` | 银环单点像素流光绕圈 + 微粒；胸口核心静默压暗 | `none` |
| `speaking` | `core` | 胸口暖金柔光随 `audioLevel` 脉动 + 开口说话；光环退回暗银静止 | `voice` |
| `music` | `music` | 佩戴 3/4 复古琥珀耳机 + 飘动音符 + 胸口随 `bassLevel` 轻踩点；**隐藏光环** | `bass` |
| `sleep` | `none` | 左侧拱背、右侧埋头蜷睡 + 漂浮 `Zzz`；**隐藏光环**（StandBy / 离线 / 静音联动） | `none` |
| `drag` | `none` | 拎起悬空惊讶表情 + 微歪光环 + 轻摆小手 | `none` |
| `peek` | `none` | 3/4 贴边半探头（默认贴右边缘朝左看；贴左边缘时运行期水平镜像） | `none` |

---

## 5. 状态优先级裁决与 B 阶段预留接口

### 5.1 统一状态优先级（`PetStateArbitrator`）
```text
DRAG > SPEAKING / LISTENING / THINKING > INTERACTION(B) > CORE_DIRECTIVE(B) > MUSIC > SLEEP / OFFLINE / MUTED > PEEK / IDLE
```

### 5.2 二期伴侣型桌宠（B 阶段）预留协议（`PetDirective`）
未来 `hm-core` 可通过 Northbound v2 下发 `pet_event` 轻量 JSON 帧：
```json
{
  "type": "pet_event",
  "mood": "happy",
  "action": "remind",
  "bubble_text": "该喝水啦",
  "ttl_ms": 5000,
  "priority": 10
}
```
客户端通过 `PetDirective.fromJson(...)` 解析并交由 `PetStateArbitrator` 参与裁决；过期（`nowMs >= createdAtMs + ttlMs`）自动失效。

### 5.3 手势语义拆分（`PetGestureEvent` / `PetGesturePolicy`）
手势层提前拆分 `TAP`、`DOUBLE_TAP`、`LONG_PRESS`、`DRAG_START/MOVE/END/DISMISS` 以及二期预留 `PAT`（连续左右轻抚）。

---

## 6. Android 悬浮窗交互状态机

- **默认常驻态**：吸附在屏幕左/右边缘的 `PEEK` 半探头状态（仅在非无屏音箱、非 Kiosk 86 墙面屏且用户手动开启并授予 `SYSTEM_ALERT_WINDOW` 后激活）。
- **单击**：从 `PEEK` 滑出桌面全显并激活半双工聆听（设置页支持改为「半隐藏单击直进全双工」）。
- **全双工切换**：语音口令 / **双击小瑞** / 房间页设置 / 长按迷你操作胶囊四路互通。
- **自动滑出与 3 秒自动贴边**：处于 `PEEK` 时遇到离线唤醒、播报回复或音乐播放自动滑出全显；对话结束空闲 **3 秒** 后轻滑回最近一侧边缘恢复 `PEEK`。
- **拖动与防打扰收起**：拖动切 `DRAG` 态并在屏幕底部浮现圆形 `× 临时收起` 热区，松手落入即隐身；常驻前台通知栏提供一键 **「唤出小瑞」** 快捷操作随时恢复。
- **长按与气泡字幕**：长按弹出轻量操作胶囊（全双工切换 / 静音 / 打开主界面 / 临时隐藏）；说话与回复时向屏幕内侧弹出短气泡字幕并自动淡出（设置页可开关）；横竖屏或折叠屏切换按相对比例保持停靠位置不越界。
