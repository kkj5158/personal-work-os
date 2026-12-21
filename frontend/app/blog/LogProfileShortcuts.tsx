import type { Profile } from "@/lib/log/api";
import { Avatar, Icon } from "./LogMedia";

export function LogProfileShortcuts({
  owner,
  profiles,
  active,
  activate,
  manage,
}: {
  owner: string;
  profiles: Profile[];
  active: Profile;
  activate: (id: string) => void;
  manage: () => void;
}) {
  const shortcuts = profiles.slice(0, 5);
  const activeInRow = shortcuts.some((profile) => profile.id === active.id);
  return (
    <div className="profile-shortcuts">
      <div className="profile-shortcut-row" role="group" aria-label="프로필 바로 전환">
        {shortcuts.map((profile) => (
          <button
            key={profile.id}
            type="button"
            className="profile-shortcut"
            aria-label={`${profile.name} (@${profile.handle})`}
            aria-pressed={profile.id === active.id}
            title={`${profile.name} (@${profile.handle})`}
            onClick={() => activate(profile.id)}
          >
            <Avatar owner={owner} profile={profile} size="avatar-sm" />
          </button>
        ))}
      </div>
      <button
        type="button"
        className="profile-shortcut-manager"
        aria-label={`프로필 전환 및 관리 · 현재 ${active.name} (@${active.handle})`}
        title={`프로필 전환 및 관리 · 현재 ${active.name} (@${active.handle})`}
        onClick={manage}
      >
        {activeInRow
          ? <Icon name="chevron" />
          : <Avatar owner={owner} profile={active} size="avatar-sm" />}
      </button>
    </div>
  );
}
