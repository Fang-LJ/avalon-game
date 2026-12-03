const api = require('../../services/avalon');
const auth = require('../../services/auth');
const ui = require('../../utils/presentation');
const round = require('../../utils/round-room');
const { settledRoleCard } = require('../../utils/cards');
Page({
  data: { gameId: null, replay: null, entries: [], error: '', loading: true, publicRoleCard: null },
  onLoad(options) {
    this.darkVote = options.voteMode === 'DARK';
    this.setData({ gameId: Number(options.gameId) });
  },
  onShow() {
    if (!auth.requireSession()) return;
    this.load();
    const pages = typeof getCurrentPages === 'function' ? getCurrentPages() : [];
    const parent = pages[pages.length - 2];
    if (parent?.route === 'pages/room/room' && parent.replayOpen && parent.data.game?.gameId === this.data.gameId)
      parent.refreshFromEvent();
  },
  openSettledRoleCard(e) {
    const { replay } = this.data;
    if (!replay) return;
    this.setData({ publicRoleCard: settledRoleCard(replay.players, e.currentTarget.dataset.playerId, replay.playerCount) });
  },
  closeSettledRoleCard() { this.setData({ publicRoleCard: null }); },
  async load() {
    this.setData({ loading: true, error: '' });
    try {
      const snapshot = await api.replay(this.data.gameId);
      const replay = round.publicTimeline(snapshot, round.isDarkVote(null, snapshot, this.darkVote));
      const target = replay.players.find(
        (p) => p.playerId === replay.assassinationTargetPlayerId,
      );
      const duration =
        replay.startedAt && replay.finishedAt
          ? Math.max(
              0,
              Math.round(
                (Date.parse(replay.finishedAt) - Date.parse(replay.startedAt)) /
                  60000,
              ),
            )
          : null;
      this.setData({
        replay: {
          ...replay,
          reasonText: ui.FINISH[replay.finishReason] || replay.finishReason,
          duration,
          targetText: target
            ? target.nickname + '（' + target.roleName + '）'
            : '',
          timeText: ui.dateText(replay.finishedAt),
        },
        entries: ui.logs(replay, replay.players, true),
      });
    } catch (e) {
      this.setData({ error: e.message || '复盘加载失败' });
    } finally {
      this.setData({ loading: false });
    }
  },
});
