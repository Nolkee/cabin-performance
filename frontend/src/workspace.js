export const roles = {
  SYSTEM_ADMIN: '系统管理员', TEAM_ASSISTANT: '队助理', TEAM_LEADER: '队负责人',
  DEPT_REVIEWER: '部门审核人', EMPLOYEE: '乘务员工', AUDITOR: '审计员',
}
const staff = ['SYSTEM_ADMIN', 'TEAM_ASSISTANT', 'TEAM_LEADER', 'DEPT_REVIEWER', 'AUDITOR']
const reviewers = ['TEAM_ASSISTANT', 'TEAM_LEADER', 'DEPT_REVIEWER', 'AUDITOR']

export const sections = [
  { key: 'dashboard', name: '工作概览', icon: '▦', group: '工作台' },
  { key: 'results', name: '绩效与排名', icon: '▤', group: '工作台', id: 'result_id',
    columns: [['employee_id','员工编号'],['base_id','归属基地'],['group_code','参评群体'],['total_score','总分'],['flight_minutes','飞行分钟'],['rank_no','排名'],['grade','等级']] },
  { key: 'result-versions', name: '核算与审核', icon: '≡', group: '工作台', roles: reviewers, id: 'version_id',
    columns: [['result_version','业务版本'],['period_label','考核周期'],['scope_id','范围'],['status','流程状态'],['source_stale','来源过期'],['formal_visible','正式可见']] },
  { key: 'publications', name: '绩效公示', icon: '▣', group: '工作台', id: 'publication_id',
    columns: [['publication_id','公示编号'],['period_id','考核月'],['status','状态'],['start_at','开始时间'],['end_at','结束时间']] },
  { key: 'appeals', name: '申诉与复核', icon: '◫', group: '工作台', id: 'appeal_id',
    columns: [['appeal_id','申诉编号'],['employee_id','员工'],['publication_id','公示'],['status','状态'],['reason','申诉原因']] },
  { key: 'employees', name: '员工档案', icon: '◎', group: '基础管理', roles: staff, id: 'employee_id',
    columns: [['employee_id','员工编号'],['display_name','姓名'],['base_id','基地'],['team_id','队别'],['qualification','资格'],['status','状态']] },
  { key: 'organizations', name: '组织架构', icon: '⌗', group: '基础管理', roles: staff, id: 'org_id',
    columns: [['org_id','组织编号'],['org_name','组织名称'],['org_type','类型'],['parent_id','上级']] },
  { key: 'assignments', name: '派驻管理', icon: '↔', group: '基础管理', roles: staff, id: 'assignment_id',
    columns: [['assignment_id','派驻编号'],['employee_id','员工'],['home_base_id','归属基地'],['destination_base_id','目的基地'],['start_at','开始时间'],['status','状态']] },
  { key: 'attendance', name: '月度考勤', icon: '◷', group: '基础管理', roles: staff, id: 'attendance_id',
    columns: [['employee_id','员工'],['period_id','考核月'],['duty_days','出勤天数'],['absence_days','缺勤天数'],['flight_minutes','飞行分钟'],['correction_status','更正状态']] },
  { key: 'events', name: '奖惩事件', icon: '⊞', group: '基础管理', roles: staff, id: 'event_id',
    columns: [['event_id','事件编号'],['employee_id','员工'],['source_no','来源编号'],['period_id','考核月'],['points_snapshot','分值'],['status','状态']] },
  { key: 'rules', name: '绩效规则', icon: '§', group: '基础管理', roles: staff, id: 'rule_key',
    columns: [['rule_id','规则编号'],['rule_name','规则名称'],['category','类别'],['rule_version','版本'],['points','分值'],['effective_from','生效日']] },
  { key: 'users', name: '账号权限', icon: '◇', group: '系统管理', roles: ['SYSTEM_ADMIN'], id: 'user_id',
    columns: [['user_id','账号编号'],['username','用户名'],['role_code','角色'],['scope_type','范围类型'],['scope_id','范围编号'],['status','状态']] },
  { key: 'audits', name: '审计日志', icon: '☷', group: '系统管理', roles: ['SYSTEM_ADMIN','DEPT_REVIEWER','AUDITOR'], id: 'audit_id',
    columns: [['occurred_at','操作时间'],['actor_id','操作者'],['service','模块'],['action','操作'],['object_id','对象'],['traceId','追踪编号']] },
]

const qualification = ['MANAGER','CABIN','CREW','PROBATION','TRAINEE']
const active = ['ACTIVE','INACTIVE']
export const categories = ['SAFETY','SERVICE','FLIGHT_OPERATION','FLIGHT_PERFORMANCE','ATTENDANCE','COST','CONDUCT','TRAINING','CONTRIBUTION']
export const categoryNames = {
  SAFETY: '安全',
  SERVICE: '服务',
  FLIGHT_OPERATION: '航班运行',
  FLIGHT_PERFORMANCE: '航班表现',
  ATTENDANCE: '生产与出勤',
  COST: '创效节支',
  CONDUCT: '作风',
  TRAINING: '训练',
  CONTRIBUTION: '其他贡献',
}
export const statusOptions = {
  employees: [['ACTIVE','在用'], ['INACTIVE','停用']],
  assignments: [['DRAFT','草稿'], ['SUBMITTED','待审核'], ['APPROVED','已通过'], ['REJECTED','已驳回'], ['CANCELLED','已取消']],
  events: [['DRAFT','草稿'], ['SUBMITTED','待审核'], ['APPROVED','已通过'], ['REJECTED','已驳回']],
  publications: [['PUBLICIZED','已公示'], ['FINALIZED','已归档'], ['SUPERSEDED','已替代']],
  appeals: [['SUBMITTED','待调查'], ['INVESTIGATING','调查中'], ['CORRECTION_PENDING','待更正'], ['RECALC_PENDING','待复算'], ['RESOLVED','已结案'], ['REJECTED','已驳回']],
}
const field = (name, label, type = 'text', options = undefined) => ({ name, label, type, options })
export const formFields = {
  employees: [field('employee_id','员工编号'), field('display_name','姓名'), field('base_id','归属基地'),
    field('team_id','乘务队'), field('qualification','资格','select',qualification), field('hire_date','入职日期','date'), field('status','状态','select',active)],
  organizations: [field('org_id','组织编号'),field('org_name','组织名称'),field('org_type','类型','select',['COMPANY','BASE','TEAM']),field('parent_id','上级组织')],
  assignments: [field('employee_id','员工编号'),field('home_base_id','归属基地'),field('destination_base_id','目的基地'),
    field('position_code','派驻岗位','select',qualification),field('start_at','开始时间（北京时间）','datetime-local'),field('end_at','结束时间（北京时间）','datetime-local')],
  events: [field('employee_id','员工编号'),field('rule_id','规则编号'),field('rule_version','规则版本'),field('source_type','来源类型','select',['NOTICE','DOCUMENT']),
    field('occurred_on','发生日期','date'),field('issued_on','发文日期','date'),field('received_on','接收日期','date'),
    field('flight_no','航班号'),field('source_no','来源编号'),field('description','事件描述','textarea')],
  attendance: [field('duty_days','出勤天数','number'),field('absence_days','缺勤天数','number'),field('flight_minutes','飞行分钟','number'),field('flight_count','班次','number')],
  rules: [field('rule_id','规则编号'),field('rule_version','规则版本'),field('rule_name','规则名称'),field('category','类别','select',categories),
    field('points','分值'),field('effective_from','生效日','date'),field('effective_to','失效日','date')],
  users: [field('user_id','账号编号'),field('username','用户名'),field('employee_id','员工编号'),field('role_code','角色','select',Object.keys(roles)),
    field('scope_type','范围类型','select',['ALL','TEAM','SELF']),field('scope_id','范围编号'),
    field('status','状态','select',['ACTIVE','DISABLED']),field('password','初始密码','password')],
  calculate: [field('period_id','月份或考核周期'),field('scope_type','范围类型','select',['ALL','BASE','TEAM']),field('scope_id','范围编号'),
    field('monthly_version_ids','月度版本 ID（周期核算使用，逗号分隔）','textarea')],
  review: [field('decision','审核决定','select',['APPROVE','REJECT']),field('comment','审核意见','textarea')],
  investigation: [field('comment','调查说明','textarea')],
  note: [field('comment','备注说明','textarea')],
  publish: [field('start_at','公示开始（北京时间）','datetime-local')],
  appeal: [field('reason','申诉原因','textarea')],
  correction: [field('appeal_id','关联申诉编号'),field('reason','更正原因','textarea')],
  decision: [field('decision','部门决定','select',['ACCEPT','REJECT']),field('reason','决定理由','textarea')],
}

export const labels = Object.fromEntries([
  ...sections.flatMap(section => section.columns ?? []),
  ...Object.values(formFields).flat().map(({name, label}) => [name, label]),
  ['version','资源锁版本'],['result_version','业务版本'],['version_id','运行版本 ID'],['approval','审核轨迹'],
  ['resolution','处理意见'],['investigation','调查说明'],['correction_status','更正状态'],['rule_set_version','规则集'],
  ['pending_revision_id','待审修订'],['effective_revision_id','生效修订'],['revision_id','修订编号'],
  ['period_label','考核周期'],['cycle_id','汇总周期'],['work_months','实际工作月数'],['raw_sum','裸分合计'],
  ['bonus','周期全勤奖'],['participation_status','参评状态'],['reviewed_by','审核人'],['reviewed_at','审核时间'],
  ['published_at','公示时间'],['refreshed_at','数据刷新时间'],
])

export const writeRoles = {
  employees: ['SYSTEM_ADMIN','DEPT_REVIEWER'], organizations: ['SYSTEM_ADMIN'], assignments: ['TEAM_ASSISTANT','DEPT_REVIEWER'],
  events: ['TEAM_ASSISTANT','DEPT_REVIEWER'], rules: ['DEPT_REVIEWER'], users: ['SYSTEM_ADMIN'],
}
