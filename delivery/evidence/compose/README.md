# 容器验收记录

2026-12-04 在 GitHub Actions 的 Linux x86_64 环境完成。实测提交为 `b88c055`，环境为 Docker 28.0.4、Docker Compose 2.38.2、MySQL 8.4.7。对应 [CI 运行](https://github.com/Nolkee/cabin-performance/actions/runs/47266077065)。

| 检查项 | 实测结果 | 记录 |
| --- | --- | --- |
| AC-36 空卷启动与重启 | 首页可访问并能加载构建后的 Vue 脚本。存活和就绪接口在启动后及重启后均返回 200。 | [部署记录](deployment.json) |
| AC-21、AC-22 全年核算 | 重启前后版本 ID 一致。2,880 条月度结果、720 条周期结果两次均为零差异。 | [重启前](baseline-and-query.json)、[重启后](baseline-after-restart.json) |
| AC-39 查询 | 50 并发，P95 365.84 毫秒，200 个样本无失败。 | [查询样本](baseline-and-query.json) |
| AC-39 核算与导入 | 240 人月度核算 385.00 毫秒，10,000 行事件导入 28.85 秒。 | [业务和性能记录](workflow-and-load.json) |

部署脚本的重启验证安排在业务流程演练之后。核算运行期间强制终止进程的证据见 [原生 MySQL 恢复实测](../recovery.json)。
