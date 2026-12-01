const api = require('../../services/avalon');
const auth = require('../../services/auth');
const { readNavigationMetrics } = require('../../utils/guest-navigation');
const { rules } = require('../../utils/presentation');
const { createDefaults, groups, readRoomRules } = require('../../utils/room-rules');
Page({
  data: {
    groups, settings: { ...createDefaults },
    counts: [5, 6, 7, 8, 9, 10],
    maxPlayers: 10,
    navTop: 50,
    firstCardTop: 96,
    rule: rules(10),
    loading: false,
  },
  onLoad() { this.updateNavigation(); },
  onResize() { this.updateNavigation(); },
  updateNavigation() {
    const { navTop, navHeight, contentTop } = readNavigationMetrics();
    this.setData({ navTop: navTop + (navHeight - 44) / 2, firstCardTop: contentTop - 4 });
  },
  goBack() {
    if (getCurrentPages().length > 1) wx.navigateBack();
    else wx.reLaunch({ url: '/pages/index/index' });
  },
  onShow() {
    auth.requireSession();
  },
  selectCount(e) {
    const maxPlayers = Number(e.currentTarget.dataset.count);
    this.setData({ maxPlayers, rule: rules(maxPlayers) });
  },
  selectRule(e) {
    const { key, index } = e.currentTarget.dataset;
    const option = groups.find(group => group.key === key)?.options[index];
    if (option && !this.data.loading) this.setData({ ['settings.' + key]: option.value });
  },
  submit() {
    if (this.data.loading) return;
    this.setData({ loading: true });
    const requested = { ...this.data.settings };
    api
      .createRoom({ maxPlayers: this.data.maxPlayers, ...requested })
      .then(room => {
        const saved = readRoomRules(room);
        const rulesWarning = !saved ? 'missing' :
          groups.some(({ key }) => saved[key] !== requested[key]) ? 'mismatch' : '';
        wx.redirectTo({ url: `/pages/room/room?roomId=${room.roomId}${rulesWarning ? '&rulesWarning=' + rulesWarning : ''}` });
      })
      .catch(() => {})
      .finally(() => this.setData({ loading: false }));
  },
});
