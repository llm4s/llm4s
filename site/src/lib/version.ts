// The version this build is: its base path (`/next/`, `/1.1/`), and the name the version menu and versions.json use
// for it (`next`, `1.1`). One build serves one version; the deploy (#3783) writes /versions.json, listing them all.
export const versionBase: string = import.meta.env.BASE_URL.endsWith('/') ? import.meta.env.BASE_URL : `${import.meta.env.BASE_URL}/`;
export const versionName: string = versionBase.replace(/^\/|\/$/g, '') || 'next';
/** The unreleased docs, built from main: not indexed by search engines, and marked on every page. */
export const isNext: boolean = versionName === 'next';
