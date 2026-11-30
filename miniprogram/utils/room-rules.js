const defaults = { voteMode: 'OPEN', maxRejections: 5, leaderMode: 'SEQUENTIAL' };
const groups = [
  { key: 'voteMode', name: '投票模式', options: [
    { value: 'OPEN', label: '明票', description: '投票结束后公开每位玩家的投票方向。' },
    { value: 'DARK', label: '暗票', description: '投票结束后仅公开同意、反对总票数。' },
  ] },
  { key: 'maxRejections', name: '强制轮规则', options: [
    { value: 3, label: '3轮强制', description: '同一任务第3次提案为必做轮。' },
    { value: 5, label: '5轮强制', description: '同一任务第5次提案为必做轮。' },
  ] },
  { key: 'leaderMode', name: '队长轮换', options: [
    { value: 'RANDOM', label: '随机队长', description: '开局随机生成队长轮换顺序。' },
    { value: 'SEQUENTIAL', label: '顺序队长', description: '开局随机选择队长，之后按座位顺序轮换。' },
  ] },
];

function ruleSummary(room) {
  return groups.map(group => {
    const value = room[group.key] ?? defaults[group.key];
    return group.options.find(option => option.value === value)?.label;
  }).filter(Boolean).join(' · ');
}

module.exports = { defaults, groups, ruleSummary };
