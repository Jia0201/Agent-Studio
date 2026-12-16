export type AppearancePreferences = {
  density: 'comfortable' | 'compact';
  motion: boolean;
};

export function readAppearancePreferences(): AppearancePreferences {
  try {
    const value = JSON.parse(
      localStorage.getItem('studio:appearance') ?? '{}'
    ) as Partial<AppearancePreferences>;
    return {
      density: value.density === 'compact' ? 'compact' : 'comfortable',
      motion: value.motion !== false,
    };
  } catch {
    return { density: 'comfortable', motion: true };
  }
}
