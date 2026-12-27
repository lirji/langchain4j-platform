<script setup lang="ts">
// 等高线由同一组轮廓插值，随容器缩放，无外部图片、字体或动画依赖。
const paths = [
  'M-40 210 Q80 100 220 175 T450 155 T720 170 V370 H-40Z',
  'M-40 170 C75 155 130 270 292 186 S494 68 720 180 V370 H-40Z',
  'M-40 198 C142 95 265 310 440 213 S600 140 720 162 V370 H-40Z',
  'M-40 268 C108 137 246 315 401 257 S598 177 720 200 V370 H-40Z',
  'M-40 243 C115 191 177 314 370 293 S611 207 720 251 V370 H-40Z',
]
const tones = ['#418c88', '#2a7776', '#155d62', '#0a474e', '#06383f']
</script>
<template>
  <svg
    class="ridge"
    viewBox="0 0 640 340"
    fill="none"
    aria-hidden="true"
    preserveAspectRatio="xMidYMid slice"
  >
    <g stroke="#c9f7e8" stroke-width=".8" opacity=".3">
      <circle v-for="r in [82, 110, 154, 216]" :key="r" cx="434" cy="145" :r="r" />
      <path d="M434 4v280M140 145h492" stroke-dasharray="2 6" />
    </g>
    <g fill="#d9fff6">
      <circle
        v-for="n in 40"
        :key="n"
        :cx="(n * 129.73) % 640"
        :cy="(n * n * 9.02) % 180"
        :r="n % 4 === 0 ? 1.5 : 0.75"
      />
      <path d="M532 29l2 8 8 2-8 2-2 8-2-8-8-2 8-2zM244 78l1 5 5 1-5 1-1 5-1-5-5-1 5-1z" />
    </g>
    <circle cx="434" cy="145" r="64" fill="var(--sun)" />
    <g v-for="(d, i) in paths" :key="i">
      <path :d="d" :fill="tones[i]" />
      <path
        v-for="j in 20"
        :key="j"
        :d="d"
        :transform="'translate(0 ' + (j - 1) * 4.5 + ')'"
        stroke="#acf8d7"
        :stroke-opacity="j === 1 ? 0.75 : 0.42 - j * 0.019"
        stroke-width=".9"
      />
    </g>
  </svg>
</template>
