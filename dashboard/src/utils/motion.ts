import { useReducedMotion } from 'framer-motion';

/**
 * The dashboard's one motion vocabulary. index.css carries the same names and
 * values as CSS custom properties (--dur-*, --ease-*), so CSS and Framer Motion
 * transitions agree.
 *
 * Framer Motion honours the operating system's reduced-motion setting through
 * <MotionConfig reducedMotion="user"> in App.tsx (transforms and layout travel
 * are dropped, opacity stays). Custom code that animates by itself
 * (requestAnimationFrame, timers that exist only to stage an animation) must
 * check usePrefersReducedMotion() and skip the animation.
 */

/** Seconds, as Framer Motion takes them. */
export const DURATION = {
  press: 0.1,
  hover: 0.16,
  state: 0.22,
  navigation: 0.3,
  disclosure: 0.34,
  close: 0.24,
  settle: 0.38,
  updateHighlight: 0.9,
} as const;

/** Structural changes: navigation, disclosures, layout settling. */
export const EASE_STRUCTURAL = [0.22, 0.7, 0.25, 1] as const;
/** Small feedback: labels, presses, hovers. */
export const EASE_FEEDBACK = 'easeOut' as const;

/** Route content arriving. The only page-entrance animation in the app. */
export const pageEnter = {
  initial: { opacity: 0, y: 6 },
  animate: { opacity: 1, y: 0 },
  transition: { duration: DURATION.navigation, ease: EASE_STRUCTURAL },
};

/** A disclosure opening to its content's height, or closing to nothing. */
export const disclosure = {
  initial: { height: 0, opacity: 0 },
  animate: { height: 'auto', opacity: 1, transition: { duration: DURATION.disclosure, ease: EASE_STRUCTURAL } },
  exit: { height: 0, opacity: 0, transition: { duration: DURATION.close, ease: EASE_STRUCTURAL } },
};

/**
 * Large content (diffs, prompts): a brief fade with no height animation, so
 * thousands of lines are never laid out frame by frame. Leaves at once.
 */
export const reveal = {
  initial: { opacity: 0 },
  animate: { opacity: 1, transition: { duration: DURATION.hover, ease: EASE_FEEDBACK } },
  exit: { opacity: 0, transition: { duration: 0 } },
};

/** A small message or label appearing in place. */
export const fadeState = {
  initial: { opacity: 0 },
  animate: { opacity: 1, transition: { duration: DURATION.state, ease: EASE_FEEDBACK } },
  exit: { opacity: 0, transition: { duration: DURATION.state, ease: EASE_FEEDBACK } },
};

/** True while the operating system asks for reduced motion; follows changes during the session. */
export function usePrefersReducedMotion(): boolean {
  return useReducedMotion() ?? false;
}
