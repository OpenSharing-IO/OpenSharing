import argparse

from opensharing import OpenSharingClient, PageRequest


def main() -> None:
    parser = argparse.ArgumentParser(
        description="List one page of shared OpenSharing shares."
    )
    parser.add_argument("profile", help="Local recipient profile file")
    args = parser.parse_args()
    with OpenSharingClient.from_profile(args.profile) as client:
        for share in client.list_shares(PageRequest(max_results=100)).items:
            print(share.name)


if __name__ == "__main__":
    main()
