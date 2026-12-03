const { readNavigationMetrics } = require('../../utils/guest-navigation');

Component({
  options: { multipleSlots: true },
  properties: { scene: Object, guessEnabled: Boolean, toolbarLocked: Boolean, notesEnabled: Boolean },
  data: { left: [], right: [], navTop: 56, navWidth: 268 },
  observers: {
    'scene.players'(players) {
      if (!Array.isArray(players)) return;
      const split = Math.ceil(players.length / 2);
      this.setData({ left: players.slice(0, split), right: players.slice(split) });
    },
  },
  lifetimes: { attached() { this.updateNavigation(); } },
  pageLifetimes: { resize() { this.updateNavigation(); } },
  methods: {
    updateNavigation() {
      const { navTop, navWidth } = readNavigationMetrics();
      this.setData({ navTop, navWidth });
    },
    leave() { if (this.data.scene?.spectator) this.triggerEvent('leave'); },
    openRole() { if (!this.data.toolbarLocked) this.triggerEvent('role'); },
    openNotes() { if (!this.data.toolbarLocked && this.data.notesEnabled) this.triggerEvent('notes'); },
    openHistory() { if (!this.data.toolbarLocked) this.triggerEvent('history'); },
    openMore() { if (!this.data.toolbarLocked) this.triggerEvent('more'); },
    select(e) { this.triggerEvent('select', e.detail); },
    guess(e) { this.triggerEvent('guess', e.detail); },
    mission(e) { if (!this.data.toolbarLocked) this.triggerEvent('mission', { missionNo: Number(e.currentTarget.dataset.mission) }); },
  },
});
