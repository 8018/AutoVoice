export const stages = ["arbiter","execution","playback"] as const;
export const labels:Record<string,string> = {
  arbiter:"仲裁",execution:"执行",playback:"播放",failed:"失败",routed:"已路由",absent:"无记录",
  fallback:"本地兜底",unknown:"未知",completed:"完成",interrupted:"中断",applied:"已应用",rejected:"拒绝",
  pending:"待回执",duplicate:"重复",multiple:"多路由",other:"其他",none:"无明确异常",
  primary:"主因",spanState:"跨度",missing:"缺结束",invalid:"时间异常",valid:"有效",abnormal:"明确异常",
  true:"是",minMs:"最小毫秒",maxMs:"上限毫秒"
};
