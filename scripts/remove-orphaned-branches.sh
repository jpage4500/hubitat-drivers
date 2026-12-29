#!/bin/bash
#
# Delete local branches that have already been fully merged into the integration
# branch. Branches are listed first (not merged, merged but checked out, orphaned),
# then you get one prompt to delete every orphan at once.
#
# The check is against the remote's copy of the integration branch, fetched first,
# so it doesn't matter whether your local copy is up to date. Remote branches are
# never deleted.
#
# Portable: it operates on the git repo this script lives in, so it can be
# copied into any project -- change only the branch name passed in at the bottom.

PROTECTED_BRANCHES="develop staging production main master"

# never delete these, no matter what the merge check says
# exact-name match -- a substring grep would also match e.g. feature/develop-crash-fix
function isProtected () {
  local branch="$1" main_branch="$2" protected

  # the branch we are comparing against is protected by definition: it is
  # trivially "merged into itself", so the merge check alone would green-light it
  [[ -n "$main_branch" && "$branch" == "$main_branch" ]] && return 0

  for protected in $PROTECTED_BRANCHES
  do
    [[ "$branch" == "$protected" ]] && return 0
  done
  return 1
}

# check if the given branch is merged into merge_ref, by any of GitHub's three merge buttons
function isMerged () {
  local merge_ref="$1" branch_ref="refs/heads/$2"
  local merge_base tree squashed cherry

  # merge commit or fast-forward: the branch's last commit is in merge_ref's history
  git merge-base --is-ancestor "$branch_ref" "$merge_ref" 2>/dev/null && return 0

  merge_base=$(git merge-base "$merge_ref" "$branch_ref" 2>/dev/null) || return 1
  tree=$(git rev-parse --verify --quiet "$branch_ref^{tree}") || return 1
  [[ -n "$merge_base" && -n "$tree" ]] || return 1

  # squash merge: put the whole branch in one temporary commit (on no branch) and look for the
  # same patch in merge_ref. git cherry prints "- <sha>" when it is there, "+ <sha>" when not
  squashed=$(GIT_AUTHOR_NAME=x GIT_AUTHOR_EMAIL=x GIT_COMMITTER_NAME=x GIT_COMMITTER_EMAIL=x \
    git commit-tree "$tree" -p "$merge_base" -m squashed 2>/dev/null) || return 1
  cherry=$(git cherry "$merge_ref" "$squashed" 2>/dev/null) || return 1
  [[ "$cherry" == "- "* ]] && return 0

  # rebase merge: every commit's patch is in merge_ref. git cherry leaves out merge commits,
  # which can hold changes of their own, so a branch with any of those doesn't count
  [[ -z "$(git rev-list --merges "$merge_ref..$branch_ref" 2>/dev/null)" ]] || return 1
  cherry=$(git cherry "$merge_ref" "$branch_ref" 2>/dev/null) || return 1
  [[ -n "$cherry" ]] && ! grep -q '^+' <<< "$cherry"
}

# path of the working folder that has this branch checked out (this one or a worktree), or empty
function checkedOutAt () {
  git for-each-ref --format='%(worktreepath)' "refs/heads/$1"
}

# single choke point for deletion: re-verifies protection + merge status at the
# moment of deletion, so nothing can drop a live branch
function deleteBranch () {
  local branch="$1" main_branch="$2" merge_ref="$3"

  if isProtected "$branch" "$main_branch"; then
    echo "  SKIP (protected):  $branch"
    return 1
  fi

  if [[ -n "$(checkedOutAt "$branch")" ]]; then
    echo "  SKIP (checked out): $branch"
    return 1
  fi

  if ! isMerged "$merge_ref" "$branch"; then
    echo "  SKIP (not merged into $merge_ref): $branch"
    return 1
  fi

  # -D because -d compares with the branch's own upstream, not with merge_ref
  git branch -D "$branch"
}

# findOrphanedBranches <repo-path> <integration-branch>
function findOrphanedBranches () {
  local REPO="$1"
  local main_branch="$2"
  local branch remote merge_ref worktree deleted=0 ans
  local -a orphaned=() active=() in_use=()

  if [[ -z "$main_branch" ]]; then
    echo "!! usage: findOrphanedBranches <repo-path> <integration-branch>"
    return 1
  fi

  cd "$REPO" || { echo "!! cannot cd to $REPO -- skipping"; return 1; }

  # compare with the remote's copy when there is one: the local copy misses
  # anything merged since the last pull
  merge_ref="$main_branch"
  remote=$(git config "branch.$main_branch.remote") || remote=origin
  if git remote get-url "$remote" >/dev/null 2>&1; then
    echo "fetching $remote..."
    git fetch --quiet --prune "$remote" || echo "!! fetch failed -- using what was last fetched"
    git rev-parse --verify --quiet "refs/remotes/$remote/$main_branch" >/dev/null && merge_ref="$remote/$main_branch"
    echo
  fi

  if ! git rev-parse --verify --quiet "$merge_ref^{commit}" >/dev/null; then
    echo "!! no '$main_branch' branch here -- skipping repo (nothing is treated as orphaned)"
    return 1
  fi

  # for-each-ref instead of parsing `git branch` output: no '*' marker, no leading
  # whitespace, no chance of picking up detached-HEAD lines
  while IFS= read -r branch
  do
    [[ -z "$branch" ]] && continue
    isProtected "$branch" "$main_branch" && continue

    if ! isMerged "$merge_ref" "$branch"; then
      active+=("$branch")
      continue
    fi

    # git refuses to delete a branch that is checked out anywhere
    worktree=$(checkedOutAt "$branch")
    if [[ -n "$worktree" ]]; then
      in_use+=("$branch  ($worktree)")
    else
      orphaned+=("$branch")
    fi
  done < <(git for-each-ref --format='%(refname:lstrip=2)' refs/heads/)

  echo "-- NOT merged into $merge_ref (${#active[@]}) -- keeping --"
  if [[ ${#active[@]} -eq 0 ]]; then
    echo "  (none)"
  else
    printf '  %s\n' "${active[@]}"
  fi
  echo

  if [[ ${#in_use[@]} -gt 0 ]]; then
    echo "-- merged but CHECKED OUT (${#in_use[@]}) -- keeping --"
    printf '  %s\n' "${in_use[@]}"
    echo "  to free one: switch branches, or 'git worktree remove <folder>' for a worktree"
    echo
  fi

  echo "-- ORPHANED, merged into $merge_ref (${#orphaned[@]}) -- deletable --"
  if [[ ${#orphaned[@]} -eq 0 ]]; then
    echo "  (none)"
    echo
    echo "nothing to delete"
    return 0
  fi
  printf '  %s\n' "${orphaned[@]}"
  echo

  echo "Delete ALL ${#orphaned[@]} orphaned branches?"
  select ans in Yes No
  do
    case $ans in
      Yes)
        for branch in "${orphaned[@]}"
        do
          deleteBranch "$branch" "$main_branch" "$merge_ref" && deleted=$((deleted + 1))
        done
        break
        ;;
      *)
        # anything other than an explicit Yes (No, a typo, an invalid number,
        # ctrl-D) deletes nothing at all
        echo "keeping everything"
        break
        ;;
    esac
  done

  echo
  echo "deleted $deleted of ${#orphaned[@]} orphaned branches"
}

# operate on the repo this script lives in, not on the caller's cwd
SCRIPT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd) || exit 1
REPO_ROOT=$(git -C "$SCRIPT_DIR" rev-parse --show-toplevel 2>/dev/null)
if [[ -z "$REPO_ROOT" ]]; then
  echo "!! $SCRIPT_DIR is not inside a git repo"
  exit 1
fi

echo ================================================
echo "$REPO_ROOT"
echo
findOrphanedBranches "$REPO_ROOT" master

echo
read -r -p 'press ENTER to exit' _
echo
