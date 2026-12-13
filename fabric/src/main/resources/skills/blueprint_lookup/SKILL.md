---
name: blueprint_lookup
description: 查找共享的 Syncmatica 投影，统计现场缺少的施工材料并核对仓库库存
---

1. 把玩家提供的图纸名交给 `find_schematics`，从 `offset` 0 开始。图纸名为空时列出第一页，按需读取下一页。
2. 找到多个同名放置时，列出名称、维度和坐标让玩家确认。找到一个时，报告它的维度和坐标。
3. 玩家问投影还缺哪些材料时，把该放置记录的 `id` 传给 `get_missing_materials` 的 `placement_id`。结果是形如 `{"minecraft:stone":12}` 的物品 ID 到数量的映射，空对象表示现场没有缺料。工具返回错误时，说明原因。
4. 玩家要求核对库存或算备料缺口时，优先调用 `find_warehouses` 与 `read_warehouse`（或按容器坐标调用 `read_container` / `read_containers`）读取已加载仓库与潜影盒库存；仅在玩家明确指定旧版单箱别名时才回退调用 `read_chest`，最后汇总每种缺少材料的现有数量、差额及是否有未加载区域。
