export type Route =
  | 'chat'
  | 'prompts'
  | 'text'
  | 'image'
  | 'audio'
  | 'video'
  | 'decision'
  | 'vector'
  | 'models'
  | 'history'
  | 'usage'
  | 'agent'
  | 'skills'
  | 'mcp';

export type AppRoute = Route | 'studio' | 'debug';

export type StudioPageId =
  | 'P00'
  | 'P01'
  | 'P02'
  | 'P03'
  | 'P04'
  | 'P05'
  | 'P06'
  | 'P07'
  | 'P08'
  | 'P09'
  | 'P10'
  | 'P11'
  | 'P12'
  | 'P13'
  | 'P14'
  | 'P15'
  | 'P16'
  | 'P17'
  | 'P18'
  | 'P19'
  | 'P20'
  | 'observation-debug'
  | 'observation-models'
  | 'observation-usage'
  | 'P21'
  | 'P22'
  | 'knowledge-tasks'
  | 'knowledge-recalls'
  | 'knowledge-test'
  | 'knowledge-graph'
  | 'P23'
  | 'P25'
  | 'P26'
  | 'P27'
  | 'P28'
  | 'tools'
  | 'prompts'
  | 'evaluations'
  | 'evaluation-datasets'
  | 'evaluation-templates'
  | 'skill-builder';

export type ObservationTab = 'telemetry' | 'debug' | 'models' | 'usage';

export type StudioPage = {
  id: StudioPageId;
  label: string;
  group: string;
  href: string;
  navigation?: boolean;
  parent?: StudioPageId;
  route?: AppRoute;
  agentView?: string;
};

export type StudioLocation = {
  route: AppRoute;
  page: StudioPageId;
  navigationPage: StudioPageId;
  label: string;
  group: string;
  href: string;
  agentView: string;
  observationTab?: ObservationTab;
  canonicalPath?: string;
};
