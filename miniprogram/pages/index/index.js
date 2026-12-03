const notes = require('../../utils/game-notes');
const auth = require('../../services/auth');
const api = require('../../services/avalon');
const ui = require('../../utils/presentation');
const { historyCard } = require('../../utils/history-presentation');
const invite = require('../../utils/invite');
const { ROOM_FULL } = require('../../utils/room-join-feedback');
const { readNavigationMetrics } = require('../../utils/guest-navigation');

function localGreeting() {
  const hour = new Date().getHours();
  if (hour < 5) return '凌晨好';
  if (hour < 9) return '早上好';
  if (hour < 12) return '上午好';
  if (hour < 14) return '中午好';
  if (hour < 18) return '下午好';
  return '晚上好';
}
Page({
  data: {
    profile: null,
    recent: null,
    currentRoom: null,
    roomChecked: false,
    roomError: false,
    loading: true,
    error: '',
    mockLogin: false,
    mockUsers: [],
    switchingMock: false,
    greeting: '',
    headerTop: 88,
    joinOpen: false,
    joinFull: null,
    joinCode: '',
    joinValid: false,
    joinFocus: false,
    joining: false,
    joinError: '',
    joinKeyboardHeight: 0,
    joinSafeTop: 88,
  },
  onLoad(options = {}) { this.recoverSettlement = options.recover === '1'; },
  onShow() {
    this.visible = true;
    if (!auth.requireSession()) return;
    this.setData({ greeting: localGreeting() });
    this.updateLayout();
    this.load();
  },
  onResize() { this.updateLayout(); },
  updateLayout() {
    this.setData({ headerTop: readNavigationMetrics().contentTop });
  },
  onHide() { this.visible = false; this.roomRequest = (this.roomRequest || 0) + 1; },
  onUnload() {
    this.onHide();
    this._unloaded = true;
  },
  load() {
    this.setData({
      loading: true,
      error: '',
      mockLogin: auth.isMockLogin(),
      mockUsers: auth.isMockLogin() ? auth.MOCK_USERS : [],
    });
    const room = this.loadCurrentRoom();
    const profileAndHistory = Promise.all([api.profile(), api.history(1, 1)])
      .then(([profile, history]) =>
        this.setData({
          profile: { ...profile, initial: ui.initial(profile.nickname) },
          recent: history.items[0] ? historyCard(history.items[0]) : null,
          currentMockKey: auth.currentMockUser().key,
        }),
      )
      .catch(() => this.setData({ error: '加载失败，点击重试' }))
      .finally(() => this.setData({ loading: false }));
    return Promise.all([room, profileAndHistory]);
  },
  async loadCurrentRoom() {
    const request = this.roomRequest = (this.roomRequest || 0) + 1;
    this.setData({ roomChecked: false, roomError: false });
    try {
      const room = await api.currentRoom();
      if (!this.visible || request !== this.roomRequest) return;
      const currentRoom = room && ['WAITING', 'PLAYING', 'FINISHED'].includes(room.status) ? room : null;
      notes.reconcileRoom(currentRoom);
      this.setData({ currentRoom, roomChecked: true });
      const resumeRoom = currentRoom?.status === 'PLAYING' ||
        (currentRoom?.status === 'FINISHED' && this.recoverSettlement);
      this.recoverSettlement = false;
      if (resumeRoom) this.returnRoom(true);
    } catch (_) {
      if (this.visible && request === this.roomRequest)
        this.setData({ currentRoom: null, roomError: true });
    }
  },
  create() {
    if (!this.data.roomChecked || this.data.currentRoom) return;
    wx.navigateTo({ url: '/pages/create/create' });
  },
  join() {
    if (!this.data.roomChecked || this.data.currentRoom || this.data.joining || !auth.requireSession()) return;
    this.setData({
      joinOpen: true, joinCode: '', joinValid: false, joinError: '',
      joinFocus: true, joinKeyboardHeight: 0,
      joinSafeTop: readNavigationMetrics().contentTop,
    });
  },
  closeJoin() {
    if (this.data.joining) return;
    this.setData({ joinOpen: false, joinFocus: false, joinKeyboardHeight: 0 });
    wx.hideKeyboard();
  },
  keepJoinOpen() {},
  joinInput(e) {
    if (this.data.joining) return;
    const joinCode = String(e.detail.value).replace(/\D/g, '').slice(0, 6);
    this.setData({ joinCode, joinValid: !!invite.validRoomCode(joinCode), joinError: '' });
    return joinCode;
  },
  joinKeyboardChange(e) {
    if (this.data.joinOpen)
      this.setData({ joinKeyboardHeight: Math.max(0, Number(e.detail.height) || 0) });
  },
  async submitJoin() {
    if (!this.data.joinOpen || this.data.joining) return;
    const roomCode = invite.validRoomCode(this.data.joinCode);
    if (!roomCode) return;
    if (!auth.requireSession()) return;
    this.setData({ joining: true, joinError: '', joinFocus: false });
    wx.hideKeyboard();
    try {
      const room = await api.joinRoom({ roomCode });
      if (this._unloaded) return;
      await new Promise((resolve, reject) => wx.navigateTo({
        url: `/pages/room/room?roomId=${room.roomId}`,
        success: resolve,
        fail: () => reject(new Error('已加入房间，页面打开失败，请重试')),
      }));
      if (!this._unloaded)
        this.setData({ joinOpen: false, joinFocus: false, joinKeyboardHeight: 0 });
    } catch (error) {
      if (this._unloaded) return;
      if (error.code === 'ACTIVE_ROOM_EXISTS') {
        wx.showToast({ title: '你已有房间', icon: 'none' });
        this.setData({ joinOpen: false, joinFocus: false, joinKeyboardHeight: 0 });
        await this.loadCurrentRoom();
      } else if (error.code === 'ROOM_FULL') {
        this.setData({ joinFull: ROOM_FULL, joinOpen: false, joinKeyboardHeight: 0 });
      } else this.setData({ joinError: error.message || '加入失败，请检查房间号后重试' });
    } finally {
      if (!this._unloaded) this.setData({ joining: false });
    }
  },
  closeFullRoom() {
    this.setData({ joinFull: null, joinCode: '', joinValid: false });
  },
  retryFullRoom() {
    this.setData({ joinFull: null, joinOpen: true }, () => this.submitJoin());
  },
  history() { wx.reLaunch({ url: '/pages/history/history' }); },
  replay() {
    if (this.data.recent)
      wx.navigateTo({
        url: `/pages/replay/replay?gameId=${this.data.recent.gameId}`,
      });
  },
  returnRoom(replace = false) {
    const { currentRoom, roomChecked } = this.data;
    if (!currentRoom || !roomChecked || this.openingRoom) return;
    this.openingRoom = true;
    const navigate = replace === true ? wx.redirectTo : wx.navigateTo;
    navigate({
      url: `/pages/room/room?roomId=${currentRoom.roomId}`,
      fail: () => wx.showToast({ title: '打开当前房间失败，请重试', icon: 'none' }),
      complete: () => { this.openingRoom = false; },
    });
  },
  selectMockUser(e) {
    if (!auth.isMockLogin() || this.data.switchingMock) return;
    this.setData({ switchingMock: true });
    auth
      .selectMockUser(e.currentTarget.dataset.key)
      .then(() => this.load())
      .catch(() => {})
      .finally(() => this.setData({ switchingMock: false }));
  },
  rules: ui.showRules,
});
