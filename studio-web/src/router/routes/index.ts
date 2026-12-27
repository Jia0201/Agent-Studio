import type { StudioPage } from '../types';
import {
  agentBuildNavPages,
  agentDetailPages,
  agentExploreNavPages,
  agentExtraRoutes,
} from './agents.routes';
import {
  experienceBuildNavPages,
  experienceDetailPages,
  experienceTopNavPages,
} from './experience.routes';
import { homeNavPages } from './home.routes';
import {
  evaluationPages,
  observationPages,
  observabilityExtraRoutes,
  observabilityNavPages,
} from './observability.routes';
import {
  playgroundExtraRoutes,
  playgroundNavPages,
} from './playground.routes';
import { resourceDetailPages, resourceNavPages } from './resources.routes';
import { settingsNavPages } from './settings.routes';

/**
 * Canonical studio page registry ordered for sidebar navigation & lookup.
 * Domain route definitions are split into dedicated `*.routes.ts` files.
 */
export const studioPages: StudioPage[] = [
  ...homeNavPages,
  ...agentExploreNavPages,
  ...playgroundNavPages,
  ...experienceTopNavPages,
  ...agentBuildNavPages,
  ...experienceBuildNavPages,
  ...resourceNavPages,
  ...observabilityNavPages,
  ...settingsNavPages,
  ...agentDetailPages,
  ...resourceDetailPages,
  ...observationPages,
  ...evaluationPages,
  ...experienceDetailPages,
];

export const extraRoutes: StudioPage[] = [
  ...agentExtraRoutes,
  ...observabilityExtraRoutes,
  ...playgroundExtraRoutes,
];

export const allDestinations: StudioPage[] = [...studioPages, ...extraRoutes];
