<template>
  <div class="login-backdrop" aria-hidden="true">
    <svg
      class="waves"
      viewBox="0 0 1600 1000"
      preserveAspectRatio="none"
      fill="none"
    >
      <defs>
        <linearGradient id="mist" x1="0" y1="0" x2="1" y2="0.4">
          <stop stop-color="#78b9ff" stop-opacity=".42" />
          <stop offset=".28" stop-color="#c9edff" stop-opacity=".42" />
          <stop offset=".6" stop-color="#ffffff" stop-opacity=".12" />
          <stop offset="1" stop-color="#97aaff" stop-opacity=".5" />
        </linearGradient>
        <linearGradient id="silk" x1=".1" y1="0" x2=".5" y2="1">
          <stop stop-color="#fff" stop-opacity=".85" />
          <stop offset=".36" stop-color="#fff" stop-opacity=".15" />
          <stop offset=".72" stop-color="#a4c7ff" stop-opacity=".6" />
          <stop offset="1" stop-color="#fff" stop-opacity=".04" />
        </linearGradient>
        <linearGradient id="haze" x1="1" y1=".2" x2=".3" y2=".7">
          <stop stop-color="#fff" stop-opacity=".08" />
          <stop offset=".4" stop-color="#e3edff" stop-opacity=".68" />
          <stop offset=".8" stop-color="#fff" stop-opacity=".84" />
          <stop offset="1" stop-color="#e2f9ff" stop-opacity=".35" />
        </linearGradient>
      </defs>
      <g class="ribbon">
        <path
          fill="url(#mist)"
          d="M-60 270C270 360 300 890 920 733S1370 236 1660 173V1100H-60Z"
        />
        <path
          fill="url(#silk)"
          d="M-60 270C270 360 300 890 920 733S1370 236 1660 173C1330 480 1320 985 740 860S70 345 -60 490Z"
        />
        <path
          stroke="#fff"
          opacity=".8"
          d="M-60 270C270 360 300 890 920 733S1370 236 1660 173"
        />
        <path
          stroke="#fff"
          opacity=".65"
          d="M-60 258C270 342 315 889 920 726S1376 247 1660 166"
        />
      </g>
      <g class="ribbon">
        <path
          fill="url(#haze)"
          d="M-60 415C244 415 371 879 968 795S1450 442 1660 338V1100H-60Z"
        />
        <path
          fill="url(#mist)"
          opacity=".6"
          d="M-60 560C350 517 504 967 1050 819S1490 480 1660 393V1100H-60Z"
        />
        <path
          fill="url(#haze)"
          d="M-60 825C414 525 545 892 1000 846S1480 648 1660 582V1100H-60Z"
        />
        <path
          stroke="#fff"
          opacity=".9"
          d="M-60 770C290 550 554 928 1000 824S1470 541 1660 476"
        />
      </g>
    </svg>
    <svg
      class="data-flow"
      viewBox="0 0 1200 800"
      preserveAspectRatio="none"
      fill="none"
    >
      <defs>
        <linearGradient id="flow-line">
          <stop stop-color="#77abf9" stop-opacity=".6" />
          <stop offset=".28" stop-color="#fff" stop-opacity=".9" />
          <stop offset=".54" stop-color="#9ab4fa" stop-opacity=".5" />
          <stop offset="1" stop-color="#fff" stop-opacity=".92" />
        </linearGradient>
        <path
          id="flow-path"
          d="M0 400 C165 465 205 733 606 633 S994 208 1210 128"
        />
      </defs>
      <g stroke="url(#flow-line)">
        <use href="#flow-path" stroke-width="1.7" />
        <path
          v-for="n in 6"
          :key="n"
          :d="
            'M0 400 C165 ' +
            (465 + n * 13) +
            ' 205 ' +
            (733 - n * 18) +
            ' 606 ' +
            (633 + n * 6) +
            ' S994 ' +
            (208 + n * 45) +
            ' 1210 ' +
            (128 + n * 39)
          "
          stroke-width="1.1"
          opacity=".7"
        />
      </g>
      <use
        class="pulse"
        href="#flow-path"
        stroke="#fff"
        stroke-width="3"
        stroke-linecap="round"
        stroke-dasharray="1 8 22 340"
      />
    </svg>
  </div>
</template>

<style scoped>
.login-backdrop {
  position: absolute;
  inset: 0;
  z-index: -1;
  width: 100%;
  height: 100%;
  pointer-events: none;
  overflow: hidden;
}
.waves {
  width: 100%;
  height: 100%;
  stroke-width: 1;
}
.data-flow {
  position: absolute;
  left: calc(25% - 106px + var(--cluster-width) * 0.315);
  width: calc(75% + 106px - var(--cluster-width) * 0.315);
  top: calc(14% + var(--cluster-width) * 0.112);
  height: 80%;
}
@media (max-width: 800px) {
  .login-backdrop {
    display: contents;
  }
  .waves,
  .data-flow {
    position: absolute;
    z-index: -1;
    pointer-events: none;
  }
  .waves {
    inset: 0;
  }
  .data-flow {
    grid-area: 1 / 1 / 2 / 2;
    left: 34%;
    width: 66%;
    top: min(29%, 14vw, 68px);
    height: 100%;
    opacity: 0.7;
  }
}
@media (prefers-reduced-motion: no-preference) {
  .ribbon {
    animation: drift 18s ease-in-out infinite alternate;
  }
  .ribbon:last-child {
    animation-duration: 24s;
    animation-direction: alternate-reverse;
  }
  .pulse {
    animation: stream 14s linear infinite;
  }
  .paused .pulse,
  .paused .ribbon {
    animation-play-state: paused;
  }
}
@keyframes stream {
  to {
    stroke-dashoffset: -371;
  }
}
@keyframes drift {
  from {
    transform: translateY(-2%);
  }
  to {
    transform: translateY(3%);
  }
}
</style>
