const notes = require('../../utils/game-notes');
const { readNavigationMetrics } = require('../../utils/guest-navigation');

Component({
  properties: {
    leaseId: Number,
    playerCount: Number,
    proposal: Object,
  },
  data: {
    value: '', cursor: -1, seats: [], confirmClear: false, keyboard: 0, safeTop: 0, limit: notes.LIMIT,
    groups: [
      { title: '关系判断', keys: [
        { label: '保', tone: 'good' }, { label: '踩', tone: 'evil' }, { label: '点车', tone: 'gold' },
        { label: '共边' }, { label: '不共边' },
      ] },
      { title: '身份判断', keys: [
        { label: '铁好', tone: 'blue' }, { label: '偏好', tone: 'blue' }, { label: '存疑' },
        { label: '偏坏', tone: 'evil' }, { label: '铁坏', tone: 'evil' },
      ] },
      { title: '逻辑符号', keys: [{ label: '→' }, { label: '≠' }, { label: '?' }, { label: '换行' }] },
    ],
  },
  observers: {
    playerCount(count) { this.setData({ seats: Array.from({ length: Math.max(0, Math.min(count, 10)) }, (_, i) => i + 1) }); },
  },
  lifetimes: {
    attached() {
      this.noteLease = this.data.leaseId;
      this.setData({ value: notes.read(this.noteLease), safeTop: readNavigationMetrics().contentTop });
    },
    detached() { notes.close(this.noteLease); },
  },
  methods: {
    noop() {},
    touchEditor() { this.caret = undefined; this.selectionEnd = undefined; },
    updateSelection({ cursor, selectionStart, selectionEnd }) {
      this.caret = Number.isInteger(selectionStart) && selectionStart >= 0 ? selectionStart :
        Number.isInteger(cursor) && cursor >= 0 ? cursor : undefined;
      this.selectionEnd = Number.isInteger(selectionEnd) ? selectionEnd : undefined;
    },
    close() { this.triggerEvent('close', { leaseId: this.noteLease }); },
    input(e) {
      const { value } = e.detail;
      if (typeof value === 'string' && notes.write(this.noteLease, value)) {
        this.updateSelection(e.detail);
        this.setData({ value: value.slice(0, notes.LIMIT) });
      }
    },
    blur(e) {
      // Input events already carried the current text. A delayed blur must not undo a shortcut.
      if (e.detail.value === notes.read(this.noteLease)) this.updateSelection(e.detail);
      this.setData({ keyboard: 0 });
    },
    keyboardChanged(e) { this.setData({ keyboard: Math.max(0, e.detail.height || 0) }); },
    shortcut(e) {
      const { text, block } = e.currentTarget.dataset;
      const record = block && this.data.proposal?.[block];
      if (block && !record) return;
      const value = notes.read(this.noteLease);
      const at = Number.isInteger(this.caret) ? this.caret : value.length;
      const end = Number.isInteger(this.selectionEnd) ? this.selectionEnd : at;
      let chunk = text === '换行' ? '\n' : text;
      if (block) {
        chunk = (at > 0 && value[at - 1] !== '\n' ? '\n' : '') + record +
          (end < value.length && value[end] !== '\n' ? '\n' : '');
      }
      const next = notes.insert(value, chunk, at, end);
      if (notes.write(this.noteLease, next.value)) {
        this.caret = next.cursor;
        this.selectionEnd = undefined;
        this.setData(next);
      }
    },
    askClear() { if (this.data.value) this.setData({ confirmClear: true }); },
    cancelClear() { this.setData({ confirmClear: false }); },
    clearNote() {
      if (notes.write(this.noteLease, '')) {
        this.caret = 0;
        this.selectionEnd = undefined;
        this.setData({ value: '', cursor: 0, confirmClear: false });
      }
    },
  },
});
