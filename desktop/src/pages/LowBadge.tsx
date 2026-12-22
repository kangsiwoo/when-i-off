import { isLowSample } from "../calibration/chain";

/** 샘플이 추천에 쓰는 기준보다 적은 값에 붙이는 "신뢰도 낮음" 태그. 충분하면 아무것도 그리지 않는다. */
export function LowBadge({ sampleCount, minSamples }: { sampleCount: number; minSamples: number }) {
  if (!isLowSample(sampleCount, minSamples)) return null;
  return <span className="badge badge-low">신뢰도 낮음</span>;
}
