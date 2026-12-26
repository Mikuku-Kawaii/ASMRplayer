/** The filled triangle is optically centered in the same box as the pause bars. */
export function PlayPauseIcon({ playing }: { playing: boolean }) {
  return (
    <svg className="play-pause-icon" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      {playing ? (
        <>
          <rect x="5.7" y="4" width="4" height="16" rx="1.6" />
          <rect x="14.3" y="4" width="4" height="16" rx="1.6" />
        </>
      ) : (
        <path d="M6 6.4C6 4.15 7.85 3.12 9.78 4.22L19.66 9.86C21.58 10.96 21.58 13.04 19.66 14.14L9.78 19.78C7.85 20.88 6 19.85 6 17.6Z" />
      )}
    </svg>
  );
}
