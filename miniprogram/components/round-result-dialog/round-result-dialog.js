Component({
  properties: { title: String, status: String, tone: String, ready: Boolean },
  methods: {
    close() { this.triggerEvent('close'); },
    confirm() { this.triggerEvent('confirm'); },
    ignore() {},
  },
});
