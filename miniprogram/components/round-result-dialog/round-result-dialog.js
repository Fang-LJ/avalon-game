Component({
  properties: {
    title: String,
    status: String,
    tone: String,
    ready: Boolean,
    danger: Boolean,
    dangerFilled: Boolean,
    showCancel: Boolean,
    showConfirm: { type: Boolean, value: true },
    cancelText: { type: String, value: "取消" },
    closeOnMask: { type: Boolean, value: true },
    confirmText: { type: String, value: '确认' },
  },
  methods: {
    maskTap() { if (this.data.closeOnMask) this.close(); },
    close() { this.triggerEvent('close'); },
    confirm() { this.triggerEvent('confirm'); },
    ignore() {},
  },
});
