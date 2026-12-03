const { ROLES, backToLogin } = require('../../utils/guest-content');
const { readNavigationMetrics } = require('../../utils/guest-navigation');
const { CARDS } = require('../../utils/cards');
Page({
  data: { roles: ROLES, selectedRole: null, previewFront: '', cardBack: CARDS.back.ROLE, overlayTop: 56 },
  onLoad() {
    this.updateLayout();
  },
  onResize() { this.updateLayout(); },
  updateLayout() { this.setData({ overlayTop: readNavigationMetrics().contentTop }); },
  openRole(e) {
    const selectedRole = ROLES.find(role => role.code === e.currentTarget.dataset.code) || null;
    this.setData({ selectedRole, previewFront: selectedRole?.card || '' });
  },
  switchLoyalArtwork() {
    if (this.data.selectedRole?.code !== 'LOYAL_SERVANT') return;
    const { MALE, FEMALE } = CARDS.loyal;
    this.setData({ previewFront: this.data.previewFront === FEMALE ? MALE : FEMALE });
  },
  closeRole() { this.setData({ selectedRole: null }); },
  ignoreTap() {},
  back: backToLogin,
});
