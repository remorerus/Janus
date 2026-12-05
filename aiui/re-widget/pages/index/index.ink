<script def>
{
  "navigationBarTitleText": "RE:Widget",
  "description": "Служебная стартовая страница отдельного агента постоянных виджетов. Голосовые команды здесь не обрабатываются."
}
</script>

<script setup>
export default {
  data: {
    title: "RE:Widget",
    detail: "Постоянные виджеты RE:Vision. Голосовые команды выполняет отдельный агент RE:Vision."
  }
};
</script>

<page>
  <view class="panel">
    <text class="heading">{{title}}</text>
    <text class="detail">{{detail}}</text>
  </view>
</page>

<style>
.panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 18px;
  border: 2px solid #40ff5e;
  border-radius: 12px;
  color: #40ff5e;
}
.heading { font-size: 22px; font-weight: 700; }
.detail { font-size: 15px; line-height: 1.35; }
</style>
