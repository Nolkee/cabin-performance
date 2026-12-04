# 云岚航空客舱人员绩效与协同管理系统

课程合成数据项目。Vue 3 前端访问 Java 17 / Spring Boot 单体后端，五个模块共享一个 MySQL 逻辑库。业务规则为 CABIN-1.1。

## 启动与登录

准备 Docker Compose，在本目录为当前 shell 设置三个独立的本地随机值，再启动。

```sh
export CABIN_DB_PASSWORD="$(openssl rand -hex 16)"
export CABIN_ROOT_PASSWORD="$(openssl rand -hex 16)"
export CABIN_DEMO_PASSWORD="$(openssl rand -hex 16)"
docker compose up --build -d
docker compose logs -f app
```

打开 http://127.0.0.1:8080。使用当前环境的演示密码，可登录 `sim_dept_reviewer`、`sim_system_admin`、`sim_auditor`、`sim_emp_0001`、`sim_team_assistant_01_01` 或三名 `sim_team_leader_01_01` 至 `sim_team_leader_01_03`。凭据以 BCrypt 哈希存储。重用数据卷时，应保留原初始化密码和数据库凭据。要启动第二套隔离环境，重新生成三个密码，再运行 `CABIN_BIND_PORT=18080 docker compose -p cabin-demo up --build -d`。独立项目名会使用独立的数据卷。

`/health` 检查存活，`/ready` 检查应用初始化及数据库连接。首次启动执行数据库迁移、基础 CSV 导入、实际 v1 核算、历史流程装载。历史公示不构成系统线上审批证据。应用关闭后保留任务和幂等记录。

本地也可使用已有 MySQL 空库。配置 `CABIN_DB_URL`、`CABIN_DB_USER`、`CABIN_DB_PASSWORD`、`CABIN_SEED_DIR`、`CABIN_DEMO_PASSWORD`（`CABIN_SEED_HISTORY=true` 启用历史流程初始化），运行以下命令。

```sh
mvn -f backend/pom.xml package
java -jar backend/target/cabin-performance-1.0.0.jar
npm --prefix frontend ci
npm --prefix frontend run dev
```

单独运行 Maven 测试时，exFAT 工作区可以用 `-Dcabin.build.directory=/tmp/cabin-build` 将构建目录放到系统盘。

## 验收

```sh
mvn -f backend/pom.xml test
python3 scripts/verify.py --output delivery/evidence/baseline-and-query.json --load
python3 scripts/exercise.py --url http://127.0.0.1:8080 --output delivery/evidence/workflow-and-load.json --bulk
```

第三条命令执行真实业务变更，应在一次性的课程测试库运行。基准比对按业务键执行，且跳过参考文件中的显示 ID。运行证据和演示步骤见 delivery。

### 容器整体验收

```sh
bash scripts/verify_compose.sh /tmp/cabin-acceptance
```

请为每次运行指定一个新证据目录。脚本用随机项目名和新数据库卷启动 Compose，验证首页与 Vue 构建产物、健康和就绪接口、全年基准、业务流程及性能。随后重启应用，核对同一数据库中的初始版本 ID。默认占用本机 18080 端口，可通过 `CABIN_BIND_PORT` 指定其他空闲端口。退出时删除本次脚本创建的容器和卷。GitHub Actions 运行同一脚本并保留 JSON 证据。已通过的实测记录见 [容器验收](delivery/evidence/compose/README.md)。

查询压测要求 50 并发下 P95 不超过 2 秒且无失败样本。240 人月度核算从提交请求前开始计时，要求 10 秒内完成。当前 CSV 导入为同步接口，10,000 行导入须在 60 秒内结束。任何一项未达标时脚本会保留测量结果并返回非零状态。

### 核算恢复实测

准备 Java 17、Python 3 及本机可执行的 `mysqld`、`mysql`。脚本会在临时目录建立专用数据库，使用随机密码和本机临时端口，结束时关闭进程并删除临时数据。

```sh
mvn -f backend/pom.xml package
python3 scripts/verify_recovery.py \
  --jar backend/target/cabin-performance-1.0.0.jar \
  --output /tmp/cabin-recovery-evidence.json
```

脚本会在初次核算取得任务租约后终止应用，重启并等待原租约到期，在同一数据库核对任务、历史版本与全年基准。随后在计分来源写入时注入 MySQL 错误，检查结果回滚、重新启动后的幂等回放及恢复写入后的重算。租约默认为 120 秒，建议预留约 3 分钟。执行记录见 [恢复实测](delivery/evidence/recovery.json)。
