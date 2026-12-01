const api = require('../../services/avalon');
const auth = require('../../services/auth');
const ui = require('../../utils/presentation');
const { readNavigationMetrics } = require('../../utils/guest-navigation');
Page({
  data: {
    profile: null,
    stats: null,
    contentTop: 88,
    error: '',
    mockLogin: false,
    dialog: '',
    rulesText: ui.RULES_TEXT,
  },
  onShow() {
    if (!auth.requireSession()) return;
    this.updateLayout();
    this.load();
  },
  onResize() { this.updateLayout(); },
  updateLayout() {
    this.setData({ contentTop: readNavigationMetrics().contentTop - 4 });
  },
  async load() {
    try {
      const [profile, stats] = await Promise.all([api.profile(), api.stats()]);
      this.setData({
        profile: { ...profile, initial: ui.initial(profile.nickname) },
        stats,
        error: '',
        mockLogin: auth.isMockLogin(),
      });
    } catch (_) {
      this.setData({ error: '个人信息加载失败，点击重试' });
    }
  },
  editProfile() {
    wx.navigateTo({ url: '/pages/profile/profile?mode=edit' });
  },
  history() {
    wx.reLaunch({ url: '/pages/history/history' });
  },
  rules() { this.setData({ dialog: 'rules' }); },
  closeDialog() { this.setData({ dialog: '' }); },
  agreement() { wx.navigateTo({ url: '/pages/legal/legal?type=agreement' }); },
  privacy() { wx.navigateTo({ url: '/pages/legal/legal?type=privacy' }); },
  about() {
    wx.showModal({
      title: '关于阿瓦隆',
      content:
        'Avalon Game V1 · 5–10 人在线阵营推理桌游。邀请朋友，用逻辑与信任寻找同伴。',
      showCancel: false,
    });
  },
  logout() { this.setData({ dialog: 'logout' }); },
  confirmLogout() {
    if (this.data.dialog !== 'logout') return;
    this.closeDialog();
    auth.logout();
    wx.reLaunch({ url: '/pages/login/login' });
  },
});
