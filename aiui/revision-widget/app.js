export default {
  onLaunch(options) {
    console.log('[RE:Widget] visual widget agent launched', options || {});
  },
  onError(error) {
    console.error('[RE:Widget] runtime error', error);
  }
};
