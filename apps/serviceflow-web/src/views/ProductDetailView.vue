<script setup lang="ts">
import { ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { api } from '../api/client'
import { useAuthStore } from '../stores/auth'
const route = useRoute(),
  auth = useAuthStore(),
  product = ref<any>()
watch(
  () => route.params.id,
  async (id, _, onCleanup) => {
    let active = true
    onCleanup(() => {
      active = false
    })
    await auth.ensureGuest()
    const account = auth.identity
    const loaded = await api<any>('/products/' + encodeURIComponent(String(id)))
    if (!active) return
    product.value = loaded
    if (auth.role === 'CUSTOMER' && auth.identity === account) {
      // 只在客户打开详情时记录。记录失败不影响查看商品。
      void api('/me/preferences/views/' + loaded.id, { method: 'POST' }).catch(() => {})
    }
  },
  { immediate: true },
)
</script>
<template>
  <div class="page" v-if="product">
    <el-card
      ><el-tag>{{ product.saleStatus }}</el-tag>
      <h1>{{ product.name }}</h1>
      <p>{{ product.brand }} · {{ product.model }} · {{ product.sku }}</p>
      <p class="price">{{ product.listPrice == null ? '暂无报价' : `¥${product.listPrice}` }}</p>
      <el-descriptions title="规格" :column="2" border
        ><el-descriptions-item
          v-for="(value, key) in product.specs"
          :key="key"
          :label="String(key)"
          >{{ value }}</el-descriptions-item
        ></el-descriptions
      >
      <div style="margin-top: 22px">
        <router-link :to="`/chat?productId=${product.id}`"
          ><el-button type="primary">咨询此商品</el-button></router-link
        >
      </div></el-card
    >
  </div>
</template>
