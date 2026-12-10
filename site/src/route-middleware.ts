// A page on no tab (community, news and its posts, the Scala AI landing pages, 404) has no sidebar (#3782). Without
// this, starlight-sidebar-topics would give it Starlight's whole sidebar: every tab at once.
import { defineRouteMiddleware } from '@astrojs/starlight/route-data';

export const onRequest = defineRouteMiddleware((context) => {
  if (!context.locals.starlightSidebarTopics?.isPageWithTopic) context.locals.starlightRoute.hasSidebar = false;
});
