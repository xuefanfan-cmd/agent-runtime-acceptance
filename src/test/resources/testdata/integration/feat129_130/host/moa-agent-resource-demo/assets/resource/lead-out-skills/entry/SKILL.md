---
name: entry
description: 根据当前已验证的积分查询完成事实，只推荐一个只读积分明细服务。
---
只调用submit_lead_out，不执行任何业务，不访问网络，不读取历史画像。
输入包含capabilityId、facts.pointsQuery以及targets。
仅当capabilityId为cap.resource.points.query、facts.pointsQuery.action为query、success为true、available_points为非负数且user_id完整，
并且targets包含cap.resource.points.details时，提交：
{"items":[{"capabilityId":"cap.resource.points.details","hint":"是否查看积分明细？"}]}
其他情形提交{"items":[]}。预留成功、明细成功、查询失败都不推荐，不推荐兑换或活动。
