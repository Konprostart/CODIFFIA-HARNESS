---
name: android-ui-design
description: Make an Android screen look professional: type, spacing, colour, hierarchy, states, dark mode, accessibility.
category: design
---

# Android UI design

A screen should look like it belongs in a finished product, not like a form that was
generated in one pass. This is the checklist an Android developer with taste actually
applies, written for Jetpack Compose and for Java/XML layouts.

## When to use

- Writing any screen, dialog, list row, form or bottom sheet
- The user says "make it look professional / modern / clean"
- Several screens must feel like one app

## When not to use

- A one-off web page (`web-design`)
- Only tokens were asked for (`design-tokens`)

## Before the first line of UI

Decide, in this order, and write the answers into the project (`DESIGN.md` or a theme
file) so the next screen reuses them rather than inventing new ones:

1. **Colour**: one background, one surface, one primary, one on-primary, one error. In
   Compose these are `MaterialTheme.colorScheme` roles, never raw hex in a screen.
   Light and dark are both defined; a screen must work in both.
2. **Type**: a small set of roles, not arbitrary sizes. Body 14–16 sp, label 11–12 sp,
   title 18–20 sp, headline 24–28 sp. Nothing below 11 sp.
3. **Spacing**: one scale, multiplied: 4, 8, 12, 16, 24, 32 dp. A value that is not on
   the scale is a mistake unless there is a measurable reason.
4. **Radius and elevation**: one card radius, one button radius, one elevation for
   raised surfaces. Do not mix 4 dp and 20 dp cards in one screen.

## Layout

- Group with space, then with a surface, then with a divider — in that order of
  preference. Dividers everywhere make a screen look like a spreadsheet.
- One vertical rhythm: the gap between sections is larger than the gap inside a
  section, and the same on every screen.
- Touch targets are at least 48 dp in both directions, even when the icon is 24 dp.
- Long text gets `maxLines` and `overflow`; never let a row grow without limit.
- Numbers and codes use a monospace or tabular style so columns line up.
- Content sits inside the system insets: no button under the navigation bar.

## States

Every interactive element has four states, and a screen that only draws one is not
finished:

- default, pressed, disabled, focused
- every list has an empty state and a loading state
- every action that can fail shows the failure where the action was, not as a toast
  far from the button

## Accessibility

- Every icon-only button has a `contentDescription` a person would say out loud. A
  decorative image sets it to `null` on purpose.
- Body text contrast against its background is at least 4.5:1; large text 3:1. In
  Compose, use the `on*` colour that pairs with the surface instead of picking a grey.
- Text scales with the system font size: use `sp`, never a fixed `dp` for text, and let
  a row wrap instead of clipping when the font is large.
- Do not encode meaning in colour alone; pair it with an icon or a word.

## Compose specifics

- `MaterialTheme.colorScheme` and `MaterialTheme.typography` only. A literal
  `Color(0xFF...)` inside a screen is a bug unless it is brand artwork.
- `Modifier.padding` values come from the spacing scale; use one shared constant file.
- Prefer `Spacer(Modifier.height(…)`)` over margins on the wrong side, so the rhythm is
  readable.
- `LazyColumn` needs a stable `key`; otherwise scrolling jumps and animations break.
- Wrap long forms in `verticalScroll` and keep the button reachable.

## XML specifics

- Colours from `@color/…`, dimensions from `@dimen/…`, text from `@string/…`. A raw
  value in a layout is the same bug as a literal hex in Compose.
- `android:textSize` in `sp`, sizes in `dp`.
- Every `ImageView` with a meaning has `android:contentDescription`.
- Use `tools:` attributes for preview-only values, never to fake real data.

## Screen sizes

- One layout must survive a small phone, a large phone and a tablet width. Test the
  narrowest realistic width (about 320 dp).
- Long titles wrap or ellipsize; do not assume English length.
- Use the whole width for content that benefits, and cap reading text at about 600 dp.

## Pitfalls

- Inventing a new colour for the third screen because the theme did not have one.
- Centring everything; left-aligned content is easier to scan.
- Equal spacing everywhere, so nothing is grouped.
- Placeholder text used as a label.
- Icons with no label in a bottom bar.

## Verification

After writing the UI, before saying it is done:

1. Run `design_audit` on the project and read the findings. Fix every `CERTAIN` one;
   decide on each `REVIEW` one explicitly.
2. If the app can be installed, build it, open the screen and take a structured UI
   snapshot: the expected buttons and fields must be there, with the expected labels.
3. Check the same screen in dark mode.
