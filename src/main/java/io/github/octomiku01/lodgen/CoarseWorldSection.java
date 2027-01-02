package io.github.octomiku01.lodgen;

/**
 * Implemented by {@code WorldSectionMixin} on Voxy's {@code WorldSection} so coarse LODs can atomically register
 * themselves in their parent's {@code nonEmptyChildren} bitmask without clearing existing real children.
 */
public interface CoarseWorldSection {
    /**
     * Atomically sets the bit for {@code childIdx} (0..7) in {@code nonEmptyChildren}.
     *
     * @return 0 if the bit was already set, 1 if added to a non-zero mask, 2 if the mask went from 0 to non-zero
     */
    int lodgen$markChildNonEmpty(int childIdx);

    /**
     * Atomically clears the bit for {@code childIdx} (0..7) in {@code nonEmptyChildren}.
     *
     * @return 0 if the bit was already cleared, 1 if cleared while other children remain, 2 if the mask became 0
     */
    int lodgen$clearChildNonEmpty(int childIdx);
}
