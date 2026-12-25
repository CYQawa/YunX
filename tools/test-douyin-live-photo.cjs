// 直接执行解析器内的脚本；仅依赖 Node.js 内置模块，无需安装 npm 包。
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { resolve } = require('node:path');
const { test } = require('node:test');
const { runInNewContext } = require('node:vm');

const source = readFileSync(resolve(__dirname,
  '../app/src/main/kotlin/com/yunx/app/data/network/video/DouyinParser.kt'), 'utf8');
const extract = source.match(/private const val EXTRACT_JS = """([\s\S]*?)"""/)[1];
const ready = source.match(/private fun readyCheckJs\(\): String = """([\s\S]*?)"""/)[1];
const imageUrl = i => `https://p.douyinpic.com/${i}?biz_tag=aweme_images`;
const motionUrl = i => `https://v.douyinvod.com/video/tos/${i}.mp4`;
const image = (i, videos = []) => ({
  src: imageUrl(i),
  closest: () => ({ querySelectorAll: () => videos.map(src => ({ currentSrc: src })) }),
});
function context(images = [], window = {}) {
  return { window, document: {
    title: '测试作品 - 抖音', querySelector: () => null,
    querySelectorAll: selector => selector === 'img' ? images : [],
  }};
}
const parse = ctx => JSON.parse(JSON.stringify(runInNewContext(extract, ctx)));

test('混合 DOM 图集保留静图空位，去重并排除推荐图', () => {
  const images = [image(1), image(2, [motionUrl(2)]), image(3), image(4, [motionUrl(4)])];
  images.push(images[1], { src: imageUrl('WEBPC_RELATED') });
  const result = parse(context(images));
  assert.equal(result.src, 'dom');
  assert.deepEqual(result.images, [1, 2, 3, 4].map(imageUrl));
  assert.deepEqual(result.motions, ['', motionUrl(2), '', motionUrl(4)]);
  assert.equal(result.motionCount, 2);
});

test('纯静态图集不产生实况资源', () => {
  const result = parse(context([1, 2, 3, 4].map(i => image(i))));
  assert.deepEqual(result.motions, ['', '', '', '']);
  assert.equal(result.motionCount, 0);
});

test('不从轮播外层视频配对，忽略静态站点视频', () => {
  const still = { src: imageUrl(1), closest: () => null };
  const result = parse(context([still, image(2, ['https://s.douyinstatic.com/placeholder.mp4'])]));
  assert.deepEqual(result.motions, ['', '']);
});

test('video source 子节点可提供动图地址', () => {
  const still = image(1);
  still.closest = () => ({ querySelectorAll: () => [{
    getAttribute: () => '', querySelector: () => ({ src: motionUrl(1) }),
  }] });
  assert.deepEqual(parse(context([still])).motions, [motionUrl(1)]);
});

test('XHR 混合图集保留配对和上游新增的作者命名字段', () => {
  const result = parse(context([], { __yunxAwemeDetail: JSON.stringify({ aweme_detail: {
    author: { uid: '123', nickname: '作者' }, create_time: 1234567890,
    images: [{ url_list: [imageUrl(1)] }, {
      url_list: [imageUrl(2)], video: { play_addr: { url_list: [motionUrl(2)] } },
    }],
  } }) }));
  assert.deepEqual(result.motions, ['', motionUrl(2)]);
  assert.equal(result.uid, '123');
  assert.equal(result.createTime, 1234567890);
});

test('普通视频仍可解析并去掉水印播放路径', () => {
  const result = parse(context([], { __yunxAwemeDetail: JSON.stringify({ aweme_detail: {
    video: { play_addr: { url_list: ['https://v.example/playwm/123'] } },
  } }) }));
  assert.equal(result.video, 'https://v.example/play/123');
  assert.deepEqual(result.images, []);
});

test('#239：首图不能立即返回，补齐后需稳定 1.5 秒', () => {
  let now = 1000;
  let images = [image(1)];
  const ctx = context();
  ctx.Date = { now: () => now };
  ctx.document.querySelectorAll = () => images;
  assert.equal(runInNewContext(ready, ctx), 'false');
  now = 2000;
  images = Array.from({ length: 20 }, (_, i) => image(i));
  assert.equal(runInNewContext(ready, ctx), 'false');
  now = 3499;
  assert.equal(runInNewContext(ready, ctx), 'false');
  now = 3500;
  assert.equal(runInNewContext(ready, ctx), 'true');
  assert.equal(parse(ctx).images.length, 20);
});
