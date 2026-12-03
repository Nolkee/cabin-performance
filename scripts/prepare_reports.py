#!/usr/bin/env python3
"""Add implementation and test evidence to the course's original Word formats."""
import argparse
import json
from pathlib import Path
from docx import Document

root = Path(__file__).resolve().parents[1]
out = root / "delivery" / "reports"
out.mkdir(exist_ok=True)
parser = argparse.ArgumentParser()
parser.add_argument("templates", type=Path)
args = parser.parse_args()
evidence = root / "delivery" / "evidence"
baseline = json.loads((evidence / "baseline-and-query.json").read_text())
workflow = json.loads((evidence / "workflow-and-load.json").read_text())
monthly = baseline["monthly"]
cycle = baseline["aggregate"]
load = baseline["query_load"]
comparison = f'月度核对 {monthly["observed_rows"]} 条，差异 {monthly["difference_count"]}。周期核对 {cycle["observed_rows"]} 条，差异 {cycle["difference_count"]}。'
performance = f'本机 MySQL 实测 50 并发，共 {load["samples"]} 个样本，P95 {load["p95_ms"]:.2f} ms，失败 {load["failures"]}。'
main = [
    ("运行架构与部署", "单一 Spring Boot 进程提供 REST API 和同源前端。Vue 管理角色工作台。五模块经应用内方法协作。MySQL 逻辑库通过版本化初始化脚本建立存储表，记录以业务种类、主键和查询分桶建立索引。"),
    ("快照、任务与事务", "核算先持久化来源快照和任务，计算完成后同一事务写入结果、来源和任务终态。写入失败回滚，另起事务保留失败原因。任务领取使用租约与领取标识，过期可在重启后回收。对状态变更执行资源锁和幂等键检查。"),
    ("运行验证", comparison + performance),
    ("证据与签署", "实际运行证据见 delivery/evidence。报告封面、组员信息、个人贡献和签署由对应组员按事实填写。原模板中的项目化参考案例供填写时核对。"),
]
parts = {
    "A": [("本人模块待确认", "按计划承担身份认证、组织员工、派驻、事件和考勤。组员提交前须确认实际职责、贡献记录和姓名学号。"),
          ("导入与审批实现", "CSV 预览和提交都校验业务键。提交在数据库事务中写入，错行整批拒绝。普通事件只能从草稿进入提交和异人审核，来源更正留下独立修订。"),
          ("实际测试证据", "workflow-and-load.json 的 AC-01 至 AC-12 涵盖越权、导入和事件审核。AC-08 的离线夹具验证了六个原始错误码。")],
    "B": [("本人模块待确认", "按计划承担月度核算、完整基地排名、半年年度汇总与统计。组员提交前须确认实际职责、贡献记录和姓名学号。"),
          ("计算过程与结果来源", "月度总分为 100 加事件净分与全勤分。分数与飞行分钟确定竞争名次。周期使用确定的月度结果版本并对工作月数求均分。"), ("实际测试证据", comparison)],
    "C": [("本人模块待确认", "按计划承担预审终审、公示申诉、导出审计和运行交付。组员提交前须确认实际职责、贡献记录和姓名学号。"),
          ("工作流与恢复", "公示绑定确定版本，申诉限定开始包含、结束排除的 48 小时窗口。更正审核后生成新候选，通过各队预审和部门终审后重新公示。"),
          ("实际测试证据", "workflow-and-load.json 的 AC-27 至 AC-35 记录并发审核冲突、公示幂等、申诉和审计轨迹。PersistenceTest 验证了写入回滚和过期任务租约恢复。")],
}

def save(template, sections, filename):
    doc = Document(template)
    doc.add_page_break()
    doc.add_heading("本组实现与运行证据", 1)
    for heading, body in sections:
        doc.add_heading(heading, 2)
        doc.add_paragraph(body)
    doc.save(out / filename)

save(next(args.templates.glob("3 *.docx")), main, "团队设计报告-待签署.docx")
for role, sections in parts.items():
    save(next(args.templates.glob("4 *.docx")), sections, f"个人设计报告-{role}-待认领.docx")
