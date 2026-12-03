const defaults = { voteMode: 'OPEN', maxRejections: 5, leaderMode: 'SEQUENTIAL' };
const createDefaults = { voteMode: 'DARK', maxRejections: 3, leaderMode: 'RANDOM' };
const groups = [
  { key: 'voteMode', name: '投票模式', options: [
    { value: 'OPEN', label: '明票', description: '投票结束后公开每位玩家的投票方向。' },
    { value: 'DARK', label: '暗票', description: '投票结束后仅公开同意、反对总票数。' },
  ] },
  { key: 'maxRejections', name: '强制轮规则', options: [
    { value: 3, label: '3轮强制', description: '同一任务第3次提案免投票，直接发车。' },
    { value: 5, label: '5轮强制', description: '同一任务第5次提案免投票，直接发车。' },
  ] },
  { key: 'leaderMode', name: '队长轮换', options: [
    { value: 'RANDOM', label: '随机队长', description: '开局随机生成队长轮换顺序。' },
    { value: 'SEQUENTIAL', label: '顺序队长', description: '开局随机选择队长，之后按座位顺序轮换。' },
  ] },
];

function readRoomRules(room) {
  if (!room || !groups.every(group => group.options.some(option => option.value === room[group.key]))) return null;
  return Object.fromEntries(groups.map(({ key }) => [key, room[key]]));
}

function ruleLabels(settings) {
  if (!settings) return [];
  return groups.map(group => group.options.find(option => option.value === settings[group.key]).label);
}

function ruleSummary(room) {
  const settings = readRoomRules(room);
  return settings ? ruleLabels(settings).join(' · ') : '配置无法获取';
}

module.exports = { defaults, createDefaults, groups, readRoomRules, ruleLabels, ruleSummary };
