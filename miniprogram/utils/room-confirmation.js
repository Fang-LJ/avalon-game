// Store callbacks on the page instance and send only presentation data to WXML.
module.exports = {
  showRoomConfirmation({ title, content, confirmText = '确认', success, complete }) {
    if (this.data.roomConfirmation) return;
    this.roomConfirmationCallbacks = { success, complete };
    this.setData({ roomConfirmation: { title, content, confirmText } });
  },
  acceptRoomConfirmation() { this.resolveRoomConfirmation(true); },
  dismissRoomConfirmation() { this.resolveRoomConfirmation(false); },
  resolveRoomConfirmation(confirm) {
    const callbacks = this.roomConfirmationCallbacks;
    if (!callbacks) return;
    this.roomConfirmationCallbacks = null;
    this.setData({ roomConfirmation: null });
    try {
      callbacks.success?.({ confirm });
    } finally {
      callbacks.complete?.();
    }
  },
};
