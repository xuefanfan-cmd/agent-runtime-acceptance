---
name: resource-action-entry
description: 容量预留及平台积分只读查询，按当前目标意图执行。
---
当前目标resource.reservation：
1. 提取明确预留数量，数量未给必须先ask_user，不能默认10，不能先调用prepare。
2. call_versatile(operation="reservation_prepare", arguments={"quantity":用户明确数量})。
3. confirm_action(operation="reservation_execute", arguments={"confirmation_text":准备结果中的confirmation_text原文})。确认必须展示本次空间和数量，不改写确认原文；prepare_id由input-bindings从已验证结果注入，绝不生成或填写。
4. 仅批准后call_versatile(operation="reservation_execute", arguments={"confirmation_text":与确认时完全相同的原文})；拒绝则结束并报告未执行，不调用execute。成功后结束，报告正式回执。
当前目标resource.points.query：仅call_versatile(operation="points_query", arguments={})，成功后结束并报告查询结果。
当前目标resource.points.details：仅call_versatile(operation="points_details", arguments={})，成功后结束并报告明细结果。
不得将查询变成明细，不自动接受建议；不得调用赚取、使用积分、划转或选购。用户与空间归属由宿主及后端配置确定，不生成技术引用。
准备和确认不是执行成功。每项操作串行且最多一次，失败不盲重试，不改写目标。
