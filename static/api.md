# 待办 API（给智能体用）

地址：`{{base}}`。这份说明在 `/api.md`，不用登录。

## 鉴权

1. 网页右上角「设置 → API 令牌」生成一个令牌（`td_` 开头）。原文只显示一次，丢了就删掉重建。
2. 每个请求带上请求头：

```
Authorization: Bearer td_xxxxxxxx
```

- 令牌的权限 = 生成它的人：只看得到、改得了这个人自己的清单和任务。
- 生成它的人被移出白名单，令牌立刻失效。网页上删掉令牌也立刻失效。
- 令牌不能管白名单、不能更新网站、不能管令牌、不能开关网页推送（`/api/admin/*`、`/api/tokens*`、`/api/push*` 回 403）。
- `POST` / `PATCH` 必须是 JSON：`Content-Type: application/json`，否则回 415。

## 约定

- 日期 `YYYY-MM-DD`，提醒时间 `YYYY-MM-DDTHH:MM`。都按**用户时区**解释（`bootstrap` 里的 `me.tz`，默认 `Asia/Shanghai`），不是 UTC。
- 日期只能在 1901～2099 年之间。
- 出错回 `{"error": "中文说明"}`：400 参数不对、401 令牌不对、403 没权限、404 找不到（或不是你的）、409 id 重复。
- id 可以不传（服务端生成）；要自己定就传 8～40 位 `[A-Za-z0-9_-]`。

## 提醒：待办自己到点弹，你不用提醒

到点提醒、跟进提醒都由待办自己弹（2026-12-18 起）：安卓 app 在手机上响，网页推到用户开了提醒的浏览器（电脑、iPhone 主屏幕）。

- **不要再按 `remind_at` / `follow_up` 给用户发提醒，也不要为它们另排定时任务**：用户会收到两遍。以前为这个排过的，删掉。
- 用户让你「X 点提醒我做 Y」：在待办里建任务（或改已有的那条）设好 `remind_at`，要催就加 `follow_up`，到点待办自己弹。你回一句设好了就行。
- 读到的 `remind_at` 只拿来转述（「明早 9 点提醒」）。`reminded: true` 只说明设的时候就已经过了点、不会再响，不代表提醒发没发过。

## 读

### `GET /api/bootstrap` —— 全部数据

```json
{
  "me": {"id": "999999999", "tz": "Asia/Shanghai", "settings": {}, "admin": false},
  "today": "2026-11-20",
  "lists": [{"id": "…", "name": "任务", "is_default": true, "color": "", "icon": "", "sort": "", "sort_desc": false, "position": 0, "created_at": 1763600000}],
  "tasks": [{
    "id": "…", "list_id": "…", "title": "买菜", "note": "",
    "important": false, "importance": 0, "my_day": null, "due": "2026-11-21",
    "remind_at": "2026-11-21T09:00", "reminded": false, "follow_up": null,
    "repeat": null, "repeat_text": "",
    "completed_at": null, "position": 0, "myday_pos": null, "day_part": null, "created_at": 1763600000, "updated_at": 1763600000,
    "steps": [{"id": "…", "title": "鸡蛋", "done": false, "position": 1}]
  }],
  "cursor": 1234
}
```

- `is_default: true` 的清单是「任务」（默认清单），不能改名、不能删。
- `completed_at` 是 UTC 秒，`null` = 没完成。
- `my_day` 是手动加入「我的一天」那天的日期；不是 `today` 就算没手动加。
- 网页的「我的一天」= `my_day == today` **或** `due <= today` 且没完成（今天到期 / 逾期自动显示，今天勾完成的留在已完成里）。所以到期的不用再设 `my_day`。
- `myday_pos` 是「我的一天」里的自定义顺序（小的在前），跟清单里的 `position` 分开；`null` = 没排过，网页上排在最上面（新建的在前）。重复任务完成后生成的下一次带着同一个值。改它用 `POST /api/reorder`（`"kind": "myday"`）。
- `day_part` 是「我的一天」里手动放的时段：`morning` 上午 / `noon` 中午 / `afternoon` 下午 / `evening` 晚上 / `none` 没安排；`null` = 没手动放过。网页上分组显示，`null` 的这样归：提醒在今天或更早的按提醒的钟点（11:00 前上午、13:00 前中午、18:00 前下午、18:00 起晚上），没提醒或提醒在以后某天的算「没安排」。按时段给用户转述时照这个归。重复任务完成后生成的下一次带着同一个值。
- `importance` 是重要性：`0` 普通 / `1` 重要（星标）/ `2` 紧急（必须今天完成，网页上没完成时标题显示红色）。`important` = `importance >= 1`（星标亮着），两个是同一件事。给用户转述时紧急的要点出来。
- `repeat_text` 是重复规则的中文说法，给人看直接用它。
- `follow_up` 是跟进提醒（见下面「改」），`null` = 没设。
- `cursor` 是变更流水的游标：接着用 `GET /api/changes?since=<cursor>` 拿这之后的改动。

### `GET /api/tasks/<id>` —— 一条任务（同上面 `tasks` 里的一项）

### `GET /api/open` —— 还没做（按截止日期分好组）

所有没完成的任务，按用户时区的今天分成五组，每条只在一组里。做每日总结直接转述这个，不用自己算日期。

```json
{
  "today": "2026-11-20", "now": "2026-11-20T08:30", "tz": "Asia/Shanghai",
  "counts": {"overdue": 2, "today": 14, "no_date": 30, "upcoming": 9, "later": 20, "total": 75},
  "groups": {"overdue": […], "today": […], "no_date": […], "upcoming": […], "later": […]},
  "cursor": 1234
}
```

- `overdue` 截止早于今天 / `today` 今天 / `no_date` 没有截止日期 / `upcoming` 1～7 天后 / `later` 更远。
- 每条 = 上面 `tasks` 里的样子，外加 `list_name`（清单名，默认清单叫「任务」）和 `days`（截止日期减今天：`-2` = 逾期 2 天，没日期是 `null`）。
- 组内顺序：截止日期早的在前 → 有提醒的按提醒时间 → 重要性高的（紧急 → 重要 → 普通） → 先建的。

### `GET /api/changes?since=<cursor>&limit=100` —— 变更流水（上次以后改了什么）

先拿一次全量（`bootstrap` 或 `open`）记下 `cursor`，以后每次带 `since=<上次回的 cursor>` 拉增量：

```json
{
  "events": [
    {"id": 1235, "at": 1763600000, "via": "web", "action": "updated", "task_id": "…", "title": "买菜", "fields": ["due", "importance"]}
  ],
  "tasks": {"<task_id>": "这条任务现在的样子（同 tasks 里的一项），删了是 null"},
  "cursor": 1235, "latest": 1235, "more": false, "gap": false
}
```

- `action`：`created` 新建 / `updated` 改了 / `completed` 完成 / `uncompleted` 取消完成 / `deleted` 删了（删清单时里面每条各记一条）。
- `fields`：这次改了哪些字段（`title note importance important my_day list_id due remind_at repeat follow_up day_part steps`）。重要性档位变了记 `importance`，星标跟着亮 / 灭（普通 ↔ 重要或紧急）再加记 `important`。排序、提醒发没发不记；什么都没变的 `PATCH` 不记。完成重复任务 = 这一条 `completed` + 下一次 `created`。
- `via` 谁改的：`web` 网页 / `api:<令牌名>` 智能体 / `bot` Telegram 按钮。
- `at` 是 UTC 秒；`title` 是改完时的标题（删了的是删之前的）。
- `more: true` = 这一页没拉完（`limit` 最多 500），马上带新的 `cursor` 再拉。
- `gap: true` = 中间有一段已经清掉了（流水只留 60 天）或游标对不上：重新拿一次全量，再从它回的 `cursor` 接着拉。
- 没有改动时 `events` 是空的，`cursor` 照样回，下次用新的。`since` 不给 = 从还留着的最早一条开始。

## 任务

### `POST /api/tasks` —— 新建

```json
{"title": "交房租", "list_id": "…", "due": "2026-12-01", "remind_at": "2026-12-01T09:00", "importance": 2}
```

只有 `title` 必填；不给 `list_id` 进默认清单。其余字段同下面「改」。回新任务。

### `PATCH /api/tasks/<id>` —— 改（只传要改的字段）

| 字段 | 值 |
|---|---|
| `title` | 文字，最长 255 |
| `note` | 备注，可多行，最长 20000 |
| `importance` | 重要性：`0` 普通 / `1` 重要 / `2` 紧急（必须今天完成，网页标题标红）。重复任务生成的下一次照样带着 |
| `important` | 老字段，跟 `importance` 只传一个：`true` = 至少「重要」（已经是紧急的不变），`false` = 普通（紧急也一起去掉） |
| `my_day` | `true` = 加入今天的「我的一天」，`false` = 移出。读回来是日期：等于今天才算在里面 |
| `day_part` | 「我的一天」里的时段：`"morning"` / `"noon"` / `"afternoon"` / `"evening"`；`"none"` = 放回「没安排」（有提醒也不归）；`null` = 不手动放，跟提醒的钟点走 |
| `list_id` | 挪到别的清单 |
| `due` | 截止日期，`null` = 去掉（同时去掉重复） |
| `remind_at` | 提醒时间，`null` = 去掉。到点由待办自己弹（安卓 app、开了提醒的浏览器），**你不用提醒**（见上面「提醒」） |
| `follow_up` | 跟进提醒 `{"every": 分钟, "times": 次数}`：到点提醒过以后还没完成，每隔 `every` 分钟再提醒一次，最多 `times` 次（`every` 10～10080，`times` 1～10，默认 1），同样由待办自己弹。要先有 `remind_at`；`null` = 不跟进 |
| `repeat` | 重复规则（见下），`null` = 不重复 |
| `completed` | `true` = 完成，`false` = 取消完成 |
| `postpone` | 推迟到明天（今天没空做）。截止日期是今天或更早的 → 明天，重复任务两种排法：`"keep"`（或 `true`）= **重复日期不变**，只挪这一次（「每周四」还是每周四）；`"shift"` = **按推迟的日期重算**以后的重复（「每周四」推到周六 → 「每周六」，「每 3 天」从明天数；每周一三五、农历初一十五这种几个落点的、法定工作日、节气只重新数，落点不动）。截止日期还没到 / 没有、手动加进今天「我的一天」的 → 明天自动在「我的一天」里（`my_day` 读回来是明天的日期），截止日期和重复都不动。提醒在今天或更早的挪到明天同一时间。不能跟 `my_day` / `due` / `remind_at` / `repeat` / `completed` 一起传；不是今天的任务、已完成的回 400 |
| `postpone_to` | 跟 `postpone` 一起传：`"tomorrow"`（默认）/ `"today"`。`"today"` = **逾期的推迟到今天**：只收截止日期早于今天的，截止日期 → 今天，`keep` / `shift` 同上（`shift` 从今天重算）；以前的提醒 → 今天同一时间（已经过了点的不补发）。今天到期 / 没逾期 / 已完成的回 400 |

回 `{"task": 改完的任务, "created": 新生成的下一次 或 null, "removed": 收回的下一次的 id 或 null}`。
完成一条重复任务时，这条变成普通的已完成任务，服务端另生成下一次（`created`）。
再取消完成：那个下一次还没完成、没改过 → 服务端把它删掉（`removed`，流水里记 `deleted`），重复规则还给这一条；
下一次改过或完成了就不收回，这一条成普通任务。

跟进提醒：按墙上时间算（09:00 隔 690 分钟 = 20:30）；勾完成就停；去掉提醒 = 跟进也去掉；改提醒时间就重新算；
提醒发晚了或者设成过去的时间，已经过了点的那几次不补发。读回来是
`{"every", "times", "at": [每一次的时间], "next": 下一次会在几点发（null = 不会再发）}`，原样传回去也行（`at` / `next` 不管）。
重复任务生成下一次时，跟进设置一起带过去。

### `POST /api/postpone/preview` —— 推迟之前先看两种排法

```json
{"ids": ["…", "…"], "to": "tomorrow"}
```

`to` 可省（默认 `"tomorrow"`）；`"today"` = 逾期的推迟到今天，回的 `to` 是今天，`next` = 今天之后的三次。

回 `{"to": "2026-11-21", "tasks": {"<id>": {"keep": {"repeat_text": "每周四", "next": ["2026-11-26", "2026-12-03", "2026-12-10"]}, "shift": {"repeat_text": "每周六", "next": ["2026-11-28", "…", "…"]}}}}`。
`next` = 明天那次之后的三次。不是重复任务、或者只挪「我的一天」的，`keep` / `shift` 都是 `null`；两种排出来一样（比如「每天」）`shift` 是 `null`，不用问。只是看看，不改数据；不是今天的任务、已完成的回 400。

### `DELETE /api/tasks/<id>`

## 重复规则

下一次是哪天**只由服务端算**，不要自己算。只给 `repeat` 不给 `due`：服务端从今天起找第一次，填进 `due`。

```
{"freq": "day",         "every": N}
{"freq": "week",        "every": N, "weekdays": [1..7]}             1 = 周一
{"freq": "month",       "every": N, "day": 1..31}                    没有这一天的月份用月底
{"freq": "year",        "every": N, "month": 1..12, "day": 1..31}
{"freq": "workday"}                                                   法定工作日（按调休）
{"freq": "lunar_month", "every": N, "ldays": [1..30]}                农历每月，比如初一十五 = [1, 15]
{"freq": "lunar_year",  "every": N, "lmonth": 1..12, "lday": 1..30, "leap": false}   农历每年，比如农历生日
{"freq": "term",        "every": N, "term": "冬至"}                  节气
```

`every` 默认 1，最大 99。农历小月没有三十就用廿九；`leap: true` = 按闰月定，那年没有这个闰月就用同名普通月。

例：每年农历八月十五提醒，早上 9 点

```json
POST /api/tasks
{"title": "中秋给家里打电话", "repeat": {"freq": "lunar_year", "lmonth": 8, "lday": 15, "leap": false}}
```

拿回 `due` 以后再 `PATCH {"remind_at": "<due>T09:00"}`。

### `POST /api/repeat/preview` —— 先看看规则会落在哪几天

```json
{"rule": {"freq": "lunar_month", "ldays": [1, 15]}, "base": "2026-11-20"}
```

回 `{"text": "每月农历初一、十五", "dates": ["2026-11-23", …]}`（头 5 次；`base` 不给 = 今天）。

## 步骤（任务里的子项）

- `POST /api/tasks/<id>/steps` `{"title": "…"}` —— 加在最后
- `PATCH /api/steps/<id>` `{"title": "…", "done": true}`
- `DELETE /api/steps/<id>`

## 清单

- `POST /api/lists` `{"name": "工作", "color": "blue", "icon": "💼"}` —— `color` 可选：`blue purple pink red orange green teal gray`
- `PATCH /api/lists/<id>` `{"name": …, "color": …, "icon": …}`
- `DELETE /api/lists/<id>` —— 里面的任务一起删

## 排序

`POST /api/reorder` `{"kind": "lists" | "tasks" | "steps" | "myday", "ids": [按新顺序的 id], "parent": …}`

`parent`：`tasks` 给清单 id（`ids` 都得在这个清单里），`steps` 给任务 id，`lists`、`myday` 不用给。

`myday` = 排「我的一天」：`ids` 给「我的一天」里还没完成的那些、按想要的顺序。只有顺序变了的才挪；没发上来的排过的任务（比如今天勾掉的重复任务生成的明天那条）跟没挪的先后不变。排过的、没完成的任务全部重编成 1..n，回 `{"ok": true, "myday_pos": {"<任务 id>": 1, …}}`（重编过的都在里面）。
`myday` 还能顺带改时段：`"day_part": {"<任务 id>": "evening"}`（值同上面 `day_part`，id 要在 `ids` 里），跟顺序一起存，要么都成、要么都不成。网页先按时段分组、组内才按 `myday_pos`，所以 `ids` 照画面从上到下给。

## 设置

`PATCH /api/settings` `{"digest_at": "08:30"}` —— 每日汇总：每天这个时间（用户时区）Telegram 机器人发一份「逾期 + 今天到期」逐条列，其余各组只给条数（分组同 `/api/open`）。`""` = 不发。机器人停过的话，过了点 3 小时内补发，再晚就等明天。

`PATCH /api/settings` `{"head_order": ["complete-many", "postpone-all", "suggest", "sort"]}` —— 网页标题栏按钮从左到右的顺序，只能是这四个、不重复；没列到的照默认顺序排在后面。

## curl 例子

```bash
T=td_xxxxxxxx
curl -s {{base}}/api/bootstrap -H "Authorization: Bearer $T"
curl -s {{base}}/api/tasks -H "Authorization: Bearer $T" \
  -H 'Content-Type: application/json' -d '{"title":"买牛奶","due":"2026-11-21"}'
```
