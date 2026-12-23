"""Identity of the official repository, independent of its public name."""
import os

REPOSITORY_ID = 1103477332
OWNER_ID = 3178592
LEGACY_NAME = 'ctqvva/JugglucoNG'
CURRENT_NAME = 'ctqvva/Glucy'
NAMES = (LEGACY_NAME, CURRENT_NAME)


def name():
    """Use GitHub's canonical name in Actions; old name remains a local read alias."""
    return os.environ.get('GITHUB_REPOSITORY', LEGACY_NAME)


def require_context():
    """Only the original repository and owner can run production controllers."""
    repo = os.environ.get('GITHUB_REPOSITORY')
    if (repo not in NAMES or os.environ.get('GITHUB_REPOSITORY_ID') != str(REPOSITORY_ID)
            or os.environ.get('GITHUB_REPOSITORY_OWNER_ID') != str(OWNER_ID)):
        raise ValueError('Production operation requires the official repository and owner')
    return repo


def canonical(metadata):
    """Validate repository API identity before using its canonical name locally."""
    if (metadata.get('id') != REPOSITORY_ID or metadata.get('owner', {}).get('id') != OWNER_ID
            or metadata.get('full_name') not in NAMES):
        raise ValueError('Unexpected official repository identity')
    return metadata['full_name']
