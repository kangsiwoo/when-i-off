import { useState } from "react";
import type { Place } from "../api/client";
import { usePlaceSearch } from "../api/queries";
import { formatLatLng } from "../map/geo";
import { placeDetail, plannerErrorMessage } from "../planner/planner";
import { useDebouncedValue } from "../planner/useDebouncedValue";

/** 입력을 멈추고 이만큼 지나면 검색한다. */
export const PLACE_SEARCH_DEBOUNCE_MS = 300;

/**
 * 주소·장소 검색 입력 (#105, `GET /places`). 입력을 멈추면 검색해 결과를 보이고, 고르면 `onChange`로 넘긴다.
 * 고른 뒤 다시 입력하면 고른 장소를 지운다 — 입력 칸과 고른 좌표가 어긋나지 않게.
 * 카카오 키가 없으면(503) 무엇을 설정해야 하는지 보인다.
 */
export function PlaceSearchInput({
  id,
  label,
  value,
  onChange,
  placeholder,
}: {
  id: string;
  label: string;
  value: Place | null;
  onChange: (place: Place | null) => void;
  placeholder?: string;
}) {
  const [text, setText] = useState(value?.name ?? "");
  /** Enter를 누른 검색어. 지금 입력과 같으면 디바운스를 기다리지 않는다. */
  const [entered, setEntered] = useState<string | null>(null);
  // 이미 골랐으면 검색하지 않는다.
  const typed = value ? "" : text.trim();
  const debounced = useDebouncedValue(typed, PLACE_SEARCH_DEBOUNCE_MS);
  const query = entered === typed ? typed : debounced;
  const search = usePlaceSearch(query);

  return (
    <div className="place-search">
      <div className="field">
        <label htmlFor={id}>{label}</label>
        <input
          id={id}
          value={text}
          placeholder={placeholder}
          autoComplete="off"
          onChange={(e) => {
            setText(e.target.value);
            if (value) onChange(null);
          }}
          onKeyDown={(e) => {
            // 한글 조합을 끝내는 Enter는 입력기의 것이다. Safari는 조합이 끝난 뒤에 보내서 keyCode 229로만 안다.
            if (e.key !== "Enter" || e.nativeEvent.isComposing || e.keyCode === 229) return;
            // 이 칸은 경로 폼 안에 있다. 막지 않으면 장소를 찾으려던 Enter가 폼을 제출한다.
            e.preventDefault();
            setEntered(typed);
          }}
        />
      </div>
      {value ? (
        <p className="small place-chosen">
          <span className="muted">고름</span> {value.name}{" "}
          <span className="muted">
            {[placeDetail(value), formatLatLng(value)].filter(Boolean).join(" · ")}
          </span>
        </p>
      ) : (
        <>
          {search.isFetching && <p className="muted small">검색 중…</p>}
          {search.error && (
            <p role="alert" className="error small">
              {plannerErrorMessage(search.error, "kakao")}
            </p>
          )}
          {search.data &&
            query !== "" &&
            (search.data.length === 0 ? (
              <p className="muted small">“{query}” 검색 결과가 없습니다.</p>
            ) : (
              <ul className="candidates" aria-label={`${label} 검색 결과`}>
                {search.data.map((p, i) => (
                  <li key={`${i}-${p.lat}-${p.lng}`}>
                    <button
                      type="button"
                      className="link-button"
                      onClick={() => {
                        onChange(p);
                        setText(p.name);
                      }}
                    >
                      {p.name}
                    </button>{" "}
                    <span className="muted small">{placeDetail(p)}</span>
                  </li>
                ))}
              </ul>
            ))}
        </>
      )}
    </div>
  );
}
