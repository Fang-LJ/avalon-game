const api = require('../../services/avalon');
const auth = require('../../services/auth');
const invite = require('../../utils/invite');
const { ROOM_FULL } = require('../../utils/room-join-feedback');

Page({
  data: { feedback: null, currentRoomId: null },
  onLoad({ roomCode, roomRootId } = {}) {
    this.roomCode = invite.validRoomCode(roomCode);
    this.roomRootId = invite.validRoomRoot(roomRootId);
    if (this.roomCode) invite.save(this.roomCode, this.roomRootId);
  },
  onShow() {
    this.visible = true;
    if (this.joinedRoom && !this.data.feedback) return this.openRoom(this.joinedRoom.roomId);
    if (!this.attempted) return this.join();
  },
  onHide() { this.visible = false; },
  onUnload() { this.visible = false; this.unloaded = true; },
  async join() {
    if (this.joining || this.redirecting || this.unloaded) return;
    if (!this.roomCode) return this.showExpired();
    if (!auth.requireSession()) return;
    this.attempted = this.joining = true;
    this.setData({ feedback: null, currentRoomId: null });
    try {
      const room = this.joinedRoom || await api.joinRoom({
        roomCode: this.roomCode, roomRootId: this.roomRootId, fromInvite: true,
      });
      this.joinedRoom = room;
      invite.clear(this.roomCode, this.roomRootId);
      if (this.visible && !this.unloaded) this.openRoom(room.roomId);
    } catch (error) {
      if (this.unloaded) return;
      if (error.code === 'ROOM_FULL') this.setData({ feedback: ROOM_FULL });
      else if (error.code === 'INVITE_EXPIRED' || error.code === 'NOT_FOUND') this.showExpired();
      else if (error.code === 'ACTIVE_ROOM_EXISTS') await this.findCurrentRoom();
      else this.showRetry();
    } finally { this.joining = false; }
  },
  async findCurrentRoom() {
    try {
      const room = await api.currentRoom();
      if (this.unloaded) return;
      if (!room) return this.showRetry();
      this.setData({
        feedback: { title: '你已有房间', description: '请先返回当前房间。' },
        currentRoomId: room.roomId,
      });
    } catch (_) { if (!this.unloaded) this.showRetry(); }
  },
  showExpired() {
    this.attempted = true;
    this.setData({ feedback: { title: '邀请已失效', description: '请向好友获取新的邀请。', expired: true } });
  },
  showRetry(title = '暂时无法进入房间') {
    this.setData({ feedback: { title, description: '请稍后重试。' } });
  },
  openRoom(roomId) {
    if (this.redirecting || !roomId) return;
    this.redirecting = true;
    invite.clear(this.roomCode, this.roomRootId);
    wx.redirectTo({
      url: '/pages/room/room?roomId=' + roomId,
      fail: () => {
        this.redirecting = false;
        if (!this.unloaded) this.showRetry('打开房间失败');
      },
    });
  },
  accept() {
    if (this.data.currentRoomId) return this.openRoom(this.data.currentRoomId);
    return this.join();
  },
  home() {
    invite.clear(this.roomCode, this.roomRootId);
    wx.reLaunch({ url: '/pages/index/index' });
  },
});
