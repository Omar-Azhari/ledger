export function Logo({ size = 24 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 32 32" aria-hidden="true" focusable="false">
      <rect width="32" height="32" rx="6" fill="#0f1b2d" />
      <path d="M9 8v16h14" fill="none" stroke="#7fd1e3" strokeWidth="2.5" strokeLinecap="square" />
      <path d="M14 13h9M14 18h9" stroke="#ffffff" strokeWidth="2" strokeLinecap="square" />
    </svg>
  );
}
